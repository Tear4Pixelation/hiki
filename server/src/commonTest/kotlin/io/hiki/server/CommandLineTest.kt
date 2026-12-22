package io.hiki.server

import io.hiki.server.accounts.runAdminCli
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `hiki-server --help` used to ignore the flag and start a local-mode server on the default data directory. */
class CommandLineTest {
    @Test
    fun noArgumentsRunTheServerAndAdminPassesItsArgumentsOn() {
        assertEquals(Invocation.Serve(), parseCommandLine(emptyList()))
        assertEquals(Invocation.Admin(listOf("reset-link", "root")), parseCommandLine(listOf("admin", "reset-link", "root")))
        assertEquals(Invocation.Admin(emptyList()), parseCommandLine(listOf("admin")))
        // Options before `admin` choose the data directory; everything after it is the admin command's.
        assertEquals(
            Invocation.Admin(listOf("setup-link", "--port", "1"), ServerOptions(dataDirectory = "/srv/hiki")),
            parseCommandLine(listOf("--data", "/srv/hiki", "admin", "setup-link", "--port", "1")),
        )
    }

    @Test
    fun theFirstRunTakesTheUrlPortHostAndDataDirectory() {
        assertEquals(
            Invocation.Serve(ServerOptions(url = "https://hiki.example.com", port = 8091, host = "0.0.0.0", dataDirectory = "/data")),
            parseCommandLine(listOf("--url", "https://Hiki.Example.com/", "--port=8091", "--host", "0.0.0.0", "--data=/data")),
        )
        assertEquals(Invocation.SetUrl("https://new.example.com", ServerOptions(dataDirectory = "/data")),
            parseCommandLine(listOf("set-url", "https://new.example.com", "--data", "/data")))
        assertEquals(Invocation.HealthCheck(ServerOptions(dataDirectory = "/data")), parseCommandLine(listOf("healthcheck", "--data", "/data")))
    }

    @Test
    fun badOptionValuesAreUsageErrors() {
        for ((arguments, message) in listOf(
            listOf("--url") to "--url needs a value.",
            listOf("--url", "hiki.example.com") to "must start with https://",
            listOf("--url", "http://hiki.example.com") to "http:// is only for this machine or a private network",
            listOf("--url", "https://hiki.example.com/hiki") to "without a path",
            listOf("--url", "https://hiki.example.com?x=1") to "without a path",
            listOf("--url", "https://user@hiki.example.com") to "isn't a plain host name",
            listOf("--port", "0") to "--port must be a number from 1 to 65535.",
            listOf("--port", "http") to "--port must be a number from 1 to 65535.",
            listOf("--data", "data") to "--data must be an absolute path",
            listOf("set-url") to "set-url needs the new URL",
            listOf("set-url", "ftp://hiki.example.com") to "must start with https://",
        )) {
            val invocation = parseCommandLine(arguments) as Invocation.Exit
            assertEquals(2, invocation.exitCode, arguments.toString())
            assertTrue(message in invocation.text, "$arguments: ${invocation.text}")
        }
        // http:// on this machine or a private network is fine, and on a public host with HIKI_ALLOW_INSECURE=1.
        assertEquals(Invocation.Serve(ServerOptions(url = "http://localhost:8090")), parseCommandLine(listOf("--url", "http://localhost:8090")))
        assertEquals(Invocation.Serve(ServerOptions(url = "http://192.168.1.5")), parseCommandLine(listOf("--url", "http://192.168.1.5")))
        assertEquals(
            Invocation.Serve(ServerOptions(url = "http://hiki.example.com")),
            parseCommandLine(listOf("--url", "http://hiki.example.com"), allowInsecure = true),
        )
    }

    @Test
    fun helpPrintsTheUsageAndExitsZero() {
        for (flag in listOf("--help", "-h")) {
            val invocation = parseCommandLine(listOf(flag)) as Invocation.Exit
            assertEquals(0, invocation.exitCode, flag)
            assertEquals(SERVER_USAGE, invocation.text)
        }
        // Every setting and every admin command is listed.
        for (name in listOf(
            "HIKI_PORT", "HIKI_HOST", "HIKI_DATA_DIR", "HIKI_PUBLIC_ORIGIN", "HIKI_WEB_DIR", "HIKI_TRUSTED_PROXIES",
            "HIKI_ALLOW_INSECURE", "setup-link", "reset-link <username>", "reset-2fa <username>",
            "--version", "$DEFAULT_PORT in local mode", "default $HOSTED_DEFAULT_PORT with a URL", "--url <url>", "--port <port>",
            "--host <addr>", "--data <dir>", "set-url <url>", "healthcheck", SETTINGS_FILE_NAME,
        )) assertTrue(name in SERVER_USAGE, name)
        // M9.7: one admin account runs the server; create-admin (a person with the server role) is gone from the help.
        assertTrue("create-admin" !in SERVER_USAGE)
    }

    @Test
    fun versionPrintsTheServerVersionAndExitsZero() {
        assertEquals(Invocation.Exit("hiki-server $SERVER_VERSION ($platformName)", 0), parseCommandLine(listOf("--version")))
    }

    @Test
    fun anUnknownArgumentIsAnErrorWithTheUsage() {
        for (arguments in listOf(listOf("--prot", "18799"), listOf("serve"), listOf("-v"), listOf("--help-me"))) {
            val invocation = parseCommandLine(arguments) as Invocation.Exit
            assertEquals(2, invocation.exitCode, arguments.toString())
            assertTrue(invocation.text.startsWith("hiki-server: unknown argument '${arguments.first()}'."), invocation.text)
            assertTrue(invocation.text.endsWith(SERVER_USAGE))
        }
    }

    @Test
    fun adminHelpAndUnknownCommandsLeaveTheDataDirectoryAlone() = runBlocking {
        val dataDirectory = Path(SystemTemporaryDirectory, "hiki-cli-${Random.nextLong().toULong()}").toString()
        val config = ServerConfig(dataDirectory = dataDirectory, port = 18_798)
        val output = mutableListOf<String>()
        assertEquals(0, runAdminCli(listOf("--help"), config) { output += it })
        assertEquals(0, runAdminCli(listOf("-h"), config) { output += it })
        assertEquals(2, runAdminCli(listOf("frobnicate"), config) { output += it })
        assertEquals(2, runAdminCli(emptyList(), config) { output += it })
        assertEquals(List(4) { ADMIN_USAGE }, output)
        assertFalse(SystemFileSystem.exists(Path(dataDirectory)), "no data directory created")
    }
}
