package io.hiki.server

/**
 * What `hiki-server`'s arguments ask for, decided before anything reads or creates a data directory: no command runs
 * the server (with `--url`, `--port`, `--host`, `--data`), `admin …` an admin command, `set-url <url>` changes the
 * stored URL, `healthcheck` asks a running server, `--help`/`-h` and `--version` print and exit. Anything else is an
 * error, never "start anyway" (an unknown flag used to start a local-mode server on the default data directory).
 */
internal sealed interface Invocation {
    data class Serve(val options: ServerOptions = ServerOptions()) : Invocation

    data class Admin(val arguments: List<String>, val options: ServerOptions = ServerOptions()) : Invocation

    /** `hiki-server set-url <url>`: store [url] (normalized) as the public URL and exit. */
    data class SetUrl(val url: String, val options: ServerOptions = ServerOptions()) : Invocation

    /** `hiki-server healthcheck`: exit 0 if the configured server answers `/api/v1/health` with 200, else 1. */
    data class HealthCheck(val options: ServerOptions = ServerOptions()) : Invocation

    /** Print [text] and exit with [exitCode] without starting anything. */
    data class Exit(val text: String, val exitCode: Int) : Invocation
}

/** The options that take a value, as `--name value` or `--name=value`. */
private val VALUE_OPTIONS = setOf("--url", "--port", "--host", "--data")

/**
 * Parses [arguments]. [allowInsecure] is `HIKI_ALLOW_INSECURE=1`: an `http://` `--url` on a public host is then
 * accepted, as for `HIKI_PUBLIC_ORIGIN`.
 */
internal fun parseCommandLine(arguments: List<String>, allowInsecure: Boolean = false): Invocation {
    var options = ServerOptions()
    var command: String? = null
    var commandArgument: String? = null
    var index = 0
    fun usageError(message: String) = Invocation.Exit("hiki-server: $message\n\n$SERVER_USAGE", EXIT_USAGE)
    while (index < arguments.size) {
        val argument = arguments[index]
        val name = argument.substringBefore('=')
        when {
            argument == "--help" || argument == "-h" -> return Invocation.Exit(SERVER_USAGE, EXIT_OK)
            argument == "--version" -> return Invocation.Exit("hiki-server $SERVER_VERSION ($platformName)", EXIT_OK)
            argument == "admin" && command == null ->
                return Invocation.Admin(arguments.drop(index + 1), options)
            name in VALUE_OPTIONS -> {
                val value = if ('=' in argument) argument.substringAfter('=') else arguments.getOrNull(++index)
                if (value.isNullOrBlank()) return usageError("$name needs a value.")
                options = when (name) {
                    "--url" -> options.copy(url = normalizePublicUrl(value, allowInsecure).getOrElse { return usageError(it.message.orEmpty()) })
                    "--port" -> options.copy(port = value.toIntOrNull()?.takeIf { it in 1..65_535 } ?: return usageError("--port must be a number from 1 to 65535."))
                    "--host" -> options.copy(host = value)
                    else -> options.copy(dataDirectory = value.takeIf { isAbsolutePath(it) } ?: return usageError("--data must be an absolute path, e.g. /var/lib/hiki."))
                }
            }
            (argument == "set-url" || argument == "healthcheck") && command == null -> command = argument
            command == "set-url" && commandArgument == null && !argument.startsWith("-") -> commandArgument = argument
            else -> return usageError("unknown argument '$argument'.")
        }
        index++
    }
    return when (command) {
        "set-url" -> {
            val url = commandArgument ?: return usageError("set-url needs the new URL, e.g. hiki-server set-url https://hiki.example.com")
            if (options.url != null) return usageError("set-url takes the URL once, without --url.")
            Invocation.SetUrl(normalizePublicUrl(url, allowInsecure).getOrElse { return usageError(it.message.orEmpty()) }, options)
        }
        "healthcheck" -> Invocation.HealthCheck(options)
        else -> Invocation.Serve(options)
    }
}

/** The admin subcommands, as `hiki-server admin` and `hiki-server --help` list them. */
internal const val ADMIN_USAGE =
    "Usage: hiki-server admin setup-link | reset-link <username> | reset-2fa <username>"

internal val SERVER_USAGE: String = """
    |Usage: hiki-server [options]                        run the sync server
    |       hiki-server set-url <url> [--data <dir>]     change the stored public URL and exit
    |       hiki-server [--data <dir>] admin <command>   run an admin command on the same data directory and exit
    |       hiki-server healthcheck [--data <dir>]       exit 0 if the server answers /api/v1/health, else 1
    |       hiki-server --help | -h                      show this help
    |       hiki-server --version                        show the version
    |
    |Options (each also an environment variable, below):
    |  --url <url>    the public URL, e.g. https://hiki.example.com: hosted mode. Given once, it is stored in the
    |                 data directory ($SETTINGS_FILE_NAME) and used at every later start; a different --url is
    |                 refused, change it with set-url. Without a URL the server runs in local mode.
    |  --port <port>  port to listen on (default $HOSTED_DEFAULT_PORT with a URL, $DEFAULT_PORT in local mode); stored
    |  --host <addr>  address to listen on (default $DEFAULT_HOST: only a proxy on this machine can connect); stored
    |  --data <dir>   absolute data directory (default: the platform data directory, e.g. ~/.local/share/hiki)
    |
    |Each setting comes from the first of: the option, the environment variable, the stored setting, the default.
    |With a URL and no admin yet, every start prints a one-time setup link for the first admin account.
    |
    |Admin commands:
    |  setup-link                              print a link that creates the admin account (new servers, and
    |                                          servers whose people still run the server: the transition)
    |  reset-link <username>                   print a password reset link for an account (24 hours)
    |  reset-2fa <username>                    remove an account's two-step verification and sign it out
    |
    |Environment:
    |  HIKI_PUBLIC_ORIGIN    the public URL, like --url, but not stored
    |  HIKI_PORT             like --port, not stored (default $HOSTED_DEFAULT_PORT with a URL, $DEFAULT_PORT in local mode)
    |  HIKI_HOST             like --host, not stored (default $DEFAULT_HOST)
    |  HIKI_DATA_DIR         like --data
    |  HIKI_WEB_DIR          absolute directory of the web app's bundle to serve at / (default: web/ next to the binary)
    |  HIKI_TRUSTED_PROXIES  comma-separated proxy addresses or networks (CIDR) whose X-Forwarded-For is trusted;
    |                        "none" for nobody (default: 127.0.0.1,::1 when listening on loopback, else nobody)
    |  HIKI_ALLOW_INSECURE   1: accept an http:// URL on a public host
    """.trimMargin()

internal const val EXIT_OK = 0

/** A usage error (an unknown argument), the same code as `hiki-server admin` without a valid command. */
internal const val EXIT_USAGE = 2
