package io.hiki.server

import io.ktor.http.Url
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString

/**
 * The settings `hiki-server` keeps in its data directory (deploy.md "Quick start"): the public URL given once with
 * `--url` (or `hiki-server set-url`), and `--port`/`--host` if given, so later starts need no flags or environment.
 */
internal const val SETTINGS_FILE_NAME = "server.conf"

/** The port a hosted server (one with a public URL) listens on unless told otherwise; local mode keeps [DEFAULT_PORT]. */
const val HOSTED_DEFAULT_PORT = 8090

/** What the command line set: each null means "not given" (then the environment, the stored settings, the default). */
internal data class ServerOptions(
    val url: String? = null,
    val port: Int? = null,
    val host: String? = null,
    val dataDirectory: String? = null,
)

/** The contents of [SETTINGS_FILE_NAME]: `key=value` lines, `#` comments; unknown keys are ignored. */
internal data class StoredSettings(val url: String? = null, val port: Int? = null, val host: String? = null) {
    fun render(): String = buildString {
        appendLine("# Written by hiki-server. Environment variables (HIKI_PUBLIC_ORIGIN, HIKI_PORT, HIKI_HOST) override these.")
        appendLine("# Change the URL with: hiki-server set-url <url>")
        url?.let { appendLine("url=$it") }
        port?.let { appendLine("port=$it") }
        host?.let { appendLine("host=$it") }
    }

    companion object {
        fun parse(text: String): StoredSettings {
            val values = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
                .associate { line -> line.substringBefore('=').trim() to line.substringAfter('=').trim() }
            return StoredSettings(
                url = values["url"]?.takeIf { it.isNotEmpty() },
                port = values["port"]?.toIntOrNull()?.takeIf { it in 1..65_535 },
                host = values["host"]?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

/**
 * The public URL [text] normalized (lower-case scheme and host, no trailing slash), or why it can't be one: `https://`,
 * or `http://` only on this machine or a private network (the same rule as [ServerConfig], `HIKI_ALLOW_INSECURE=1`
 * aside); a host and nothing after it (no path, query, fragment or user name).
 */
internal fun normalizePublicUrl(text: String, allowInsecure: Boolean = false): Result<String> {
    val trimmed = text.trim().trimEnd('/')
    val scheme = trimmed.substringBefore("://", "").lowercase()
    fun refuse(reason: String) = Result.failure<String>(IllegalArgumentException("'$text' can't be the server's URL: $reason"))
    if (scheme != "https" && scheme != "http") return refuse("it must start with https://, e.g. https://hiki.example.com")
    val authority = trimmed.substringAfter("://")
    if (authority.isEmpty()) return refuse("it has no host name")
    if (authority.any { it == '/' || it == '?' || it == '#' }) return refuse("only the scheme and host, without a path, e.g. https://hiki.example.com")
    if ('@' in authority || authority.any { it.isWhitespace() }) return refuse("it isn't a plain host name")
    val url = try { Url("$scheme://$authority") } catch (failure: Exception) { return refuse("it isn't a valid URL") }
    if (url.host.isEmpty()) return refuse("it has no host name")
    val normalized = "$scheme://" + authority.lowercase()
    if (scheme == "http" && !allowInsecure && !ServerConfig.isPrivateHttpOrigin(normalized)) {
        return refuse("http:// is only for this machine or a private network; use https:// behind a TLS proxy (Caddy, nginx)")
    }
    return Result.success(normalized)
}

/** What starting with [options] does to the stored settings: nothing, store new ones, or refuse (a silent URL change). */
internal sealed interface SettingsUpdate {
    data object Unchanged : SettingsUpdate
    data class Store(val settings: StoredSettings) : SettingsUpdate
    data class Refused(val message: String) : SettingsUpdate
}

/**
 * The first `--url` is stored; the same URL again is fine; a different one is refused: the URL is part of every
 * session cookie, link and app sign-in, so it changes only with `hiki-server set-url`. `--port` and `--host` are
 * stored whenever given.
 */
internal fun updateStoredSettings(stored: StoredSettings, options: ServerOptions): SettingsUpdate {
    val url = options.url
    if (url != null && stored.url != null && url != stored.url) {
        return SettingsUpdate.Refused(
            "hiki-server: this server's URL is ${stored.url}, not $url. Leave out --url to keep it, or change it on purpose " +
                "with: hiki-server set-url $url",
        )
    }
    val updated = stored.copy(url = url ?: stored.url, port = options.port ?: stored.port, host = options.host ?: stored.host)
    return if (updated == stored) SettingsUpdate.Unchanged else SettingsUpdate.Store(updated)
}

/** True for a loopback listen address, from which only this machine (the reverse proxy) can connect. */
internal fun isLoopbackHost(host: String): Boolean {
    val bare = host.trim().removeSurrounding("[", "]").lowercase()
    return bare == "localhost" || bare == "::1" || bare.startsWith("127.")
}

/** `HIKI_TRUSTED_PROXIES`' default: the proxy on this machine when the server listens on loopback only, else nobody. */
internal fun defaultTrustedProxies(host: String): Set<String> = if (isLoopbackHost(host)) setOf("127.0.0.1", "::1") else emptySet()

/**
 * The server's configuration. Each setting comes from the first of: the command line ([options]), the environment
 * ([environment]: `HIKI_*`), the data directory's [SETTINGS_FILE_NAME] ([stored]), the default. The data directory
 * itself can't be stored there: `--data`, then `HIKI_DATA_DIR`, then [defaultDataDirectory]. The web app is
 * `HIKI_WEB_DIR`, else [bundledWebDirectory] (a release's `web/` next to the binary).
 */
internal fun resolveServerConfig(
    options: ServerOptions,
    environment: (String) -> String?,
    stored: (dataDirectory: String) -> StoredSettings,
    defaultDataDirectory: () -> String,
    bundledWebDirectory: () -> String?,
): ServerConfig {
    fun setting(name: String) = environment(name)?.takeIf { it.isNotBlank() }?.trim()
    val dataDirectory = options.dataDirectory ?: setting("HIKI_DATA_DIR") ?: defaultDataDirectory()
    val storedSettings = if (isAbsolutePath(dataDirectory)) stored(dataDirectory) else StoredSettings()
    val publicOrigin = (options.url ?: setting("HIKI_PUBLIC_ORIGIN") ?: storedSettings.url)?.trimEnd('/')
    val host = options.host ?: setting("HIKI_HOST") ?: storedSettings.host ?: DEFAULT_HOST
    val port = options.port ?: setting("HIKI_PORT")?.toIntOrNull() ?: storedSettings.port
        ?: if (publicOrigin != null) HOSTED_DEFAULT_PORT else DEFAULT_PORT
    // Set (even empty, or "none"): exactly that list. Unset: the local proxy, if the server listens on loopback only.
    val trustedProxies = environment("HIKI_TRUSTED_PROXIES")?.let { value ->
        value.split(',').map { it.trim() }.filter { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }.toSet()
    } ?: defaultTrustedProxies(host)
    return ServerConfig(
        dataDirectory = dataDirectory,
        port = port,
        host = host,
        publicOrigin = publicOrigin,
        webDirectory = setting("HIKI_WEB_DIR") ?: bundledWebDirectory(),
        trustedProxies = trustedProxies,
        allowInsecure = environment("HIKI_ALLOW_INSECURE") == "1",
        limits = ServerLimits.fromEnvironment(environment),
        favicons = environment("HIKI_FAVICONS")?.trim()?.lowercase() !in setOf("off", "0", "false", "no"),
    )
}

/** [dataDirectory]'s stored settings, or none if it has no [SETTINGS_FILE_NAME] yet. Never creates anything. */
internal fun readStoredSettings(dataDirectory: String): StoredSettings {
    val path = Path(dataDirectory, SETTINGS_FILE_NAME)
    if (!SystemFileSystem.exists(path)) return StoredSettings()
    return StoredSettings.parse(SystemFileSystem.source(path).buffered().use { it.readString() })
}

/** Writes [settings] to [dataDirectory] (created 0700 if missing) atomically, mode 0600. */
internal fun writeStoredSettings(dataDirectory: String, settings: StoredSettings) {
    prepareDataDirectory(dataDirectory)
    val path = Path(dataDirectory, SETTINGS_FILE_NAME)
    val temporary = Path(dataDirectory, "$SETTINGS_FILE_NAME.tmp")
    SystemFileSystem.sink(temporary).buffered().use { it.writeString(settings.render()) }
    runCatching { restrictToOwner(temporary.toString(), isDirectory = false) }
    SystemFileSystem.atomicMove(temporary, path)
}

/** A release's web app: `web/` next to the `hiki-server` binary, if it holds an `index.html`. */
internal fun bundledWebDirectory(): String? {
    val executable = executablePath() ?: return null
    val directory = executable.substringBeforeLast('/', "").ifEmpty { return null } + "/web"
    return directory.takeIf { SystemFileSystem.exists(Path(it, "index.html")) }
}

/**
 * `hiki-server set-url <url>`: stores [url] as the server's public URL (the first time, or a deliberate change) and
 * exits. Returns the exit code.
 */
internal fun changeStoredUrl(url: String, options: ServerOptions, output: (String) -> Unit): Int {
    val config = try {
        resolveServerConfig(options.copy(url = url), ::environmentVariable, ::readStoredSettings, ::defaultDataDirectory) { null }
    } catch (failure: IllegalArgumentException) {
        output("hiki-server: ${failure.message}")
        return EXIT_USAGE
    }
    val stored = readStoredSettings(config.dataDirectory)
    if (stored.url == url) {
        output("The server's URL is already $url (stored in ${config.dataDirectory}/$SETTINGS_FILE_NAME).")
        return EXIT_OK
    }
    writeStoredSettings(config.dataDirectory, stored.copy(url = url))
    output(
        if (stored.url == null) "The server's URL is now $url (stored in ${config.dataDirectory}/$SETTINGS_FILE_NAME)."
        else "The server's URL is now $url (was ${stored.url}). Restart the server; everyone signs in again at the new address, " +
            "and links made for the old one stop working.",
    )
    environmentVariable("HIKI_PUBLIC_ORIGIN")?.takeIf { it.isNotBlank() && it.trimEnd('/') != url }?.let { overriding ->
        output("Note: HIKI_PUBLIC_ORIGIN=$overriding is set and overrides the stored URL. Remove it from the environment.")
    }
    return EXIT_OK
}
