package io.hiki.server.accounts

import io.hiki.server.ServerConfig
import io.hiki.server.freshDataDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Usernames, passwords, names, addresses, `next` paths and the hosted origin rule (A1, A4, A35). */
class CredentialPolicyTest {
    @Test
    fun usernamesAreLowercasedAndLimitedToTheirAlphabet() {
        assertEquals("jan", Usernames.normalize("  Jan "))
        assertEquals("mira.k_2-x", Usernames.normalize("Mira.K_2-x"))
        for (bad in listOf("ab", "a".repeat(33), "jan doe", "jän", "ｊａｎ", "jan@example.com", "", "jan/../x")) {
            assertNull(Usernames.normalize(bad), bad)
        }
        assertEquals("a".repeat(32), Usernames.normalize("a".repeat(32)))
    }

    @Test
    fun passwordsFollowNistRules() {
        assertNull(PasswordPolicy.check(GOOD_PASSWORD, "jan", 12))
        assertNull(PasswordPolicy.check("ünïcödé ïs fïne", "jan", 12), "any Unicode")
        assertEquals(AuthRefusal.PasswordTooShort, PasswordPolicy.check("elevenchars", "jan", 12))
        assertEquals(AuthRefusal.PasswordTooLong, PasswordPolicy.check("x".repeat(257), "jan", 12))
        assertNull(PasswordPolicy.check("x".repeat(256), "jan", 12), "no composition rules")
        assertEquals(AuthRefusal.PasswordTooCommon, PasswordPolicy.check("Password1234", "jan", 12))
        assertEquals(AuthRefusal.PasswordIsUsername, PasswordPolicy.check(" Mira.Kowalski ", "mira.kowalski", 12))
    }

    /** G37: the 8-or-more-character part of SecLists' NCSC top 100,000, matched case-insensitively on what was typed. */
    @Test
    fun thePublishedCommonPasswordListIsUsed() {
        assertEquals(46483, PasswordPolicy.commonPasswordCount)
        for (common in listOf("q1w2e3r4t5y6", "1qaz2wsx3edc", "QWERTYUIOP123", "iloveyou1234", "Administrator", "welcome12345")) {
            assertEquals(AuthRefusal.PasswordTooCommon, PasswordPolicy.check(common, "jan", 12), common)
        }
        // The 8+ part (2026-12-01, people's minimum is 8): short common passwords are refused too.
        for (common in listOf("password", "12345678", "iloveyou", "Password1")) {
            assertEquals(AuthRefusal.PasswordTooCommon, PasswordPolicy.check(common, "jan", 8), common)
        }
        assertNull(PasswordPolicy.check("q1w2e3r4t5y6 ", "jan", 12), "as typed: a trailing space makes it another password")
        // A random strong password (20 characters from a CSPRNG) is accepted.
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_."
        val random = io.hiki.server.crypto.secureRandomBytes(20).joinToString("") { alphabet[(it.toInt() and 0xFF) % alphabet.length].toString() }
        assertNull(PasswordPolicy.check(random, "jan", 12), random)
    }

    @Test
    fun displayAndDeviceNames() {
        assertEquals("Jan", DisplayNames.normalize("  Jan  "))
        assertNull(DisplayNames.normalize(""))
        assertNull(DisplayNames.normalize("x".repeat(65)))
        assertNull(DisplayNames.normalize("Jan\u0000"))
        assertEquals("Firefox on Linux", DeviceNames.fromUserAgent("Mozilla/5.0 (X11; Linux x86_64; rv:146.0) Gecko/20100101 Firefox/146.0"))
        assertEquals("Chrome on Windows", DeviceNames.fromUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0 Safari/537.36"))
        assertEquals("Safari on iOS", DeviceNames.fromUserAgent("Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1"))
        assertEquals("Browser", DeviceNames.fromUserAgent(null))
        assertEquals("x".repeat(64), DeviceNames.normalize("x".repeat(100), "fallback"))
    }

    @Test
    fun addressesAreGroupedAndForwardedOnlyByTrustedProxies() {
        assertEquals(ClientAddress("203.0.113.7", "203.0.113.0/24"), ClientAddresses.describe("203.0.113.7"))
        assertEquals(ClientAddress("2001:db8:1:2::/64", "2001:db8:1::/48"), ClientAddresses.describe("2001:db8:1:2:3:4:5:6"))
        assertEquals(ClientAddress("2001:db8:0:0::/64", "2001:db8:0::/48"), ClientAddresses.describe("[2001:db8::1]"))
        assertEquals(ClientAddress("192.0.2.1", "192.0.2.0/24"), ClientAddresses.describe("::ffff:192.0.2.1"), "IPv4-mapped")
        assertEquals("unknown", ClientAddresses.describe("localhost").coarse)
        val proxies = setOf("127.0.0.1")
        assertEquals("198.51.100.4", ClientAddresses.resolve("127.0.0.1", "198.51.100.4", proxies).limitKey)
        assertEquals("198.51.100.4", ClientAddresses.resolve("127.0.0.1", "6.6.6.6, 198.51.100.4", proxies).limitKey, "the right-most entry: a client can prepend anything")
        assertEquals("198.51.100.4", ClientAddresses.resolve("127.0.0.1", "198.51.100.4, 127.0.0.1", proxies).limitKey, "trusted hops are skipped")
        assertEquals("203.0.113.9", ClientAddresses.resolve("203.0.113.9", "198.51.100.4", proxies).limitKey, "an untrusted peer can't forward")
        assertEquals("203.0.113.9", ClientAddresses.resolve("203.0.113.9", null, proxies).limitKey)
    }

    @Test
    fun nextPathsStayOnThisOrigin() {
        assertEquals("/login/app?request=abc", SignInService.safeNextPath("/login/app?request=abc"))
        assertEquals("/", SignInService.safeNextPath("/"))
        for (bad in listOf("https://evil.example", "//evil.example", "/\\evil.example", "evil", "/a b", "/x\u0000", "", null, "/" + "a".repeat(2_000))) {
            assertNull(SignInService.safeNextPath(bad), bad)
        }
    }

    @Test
    fun waitsReadLikeAPersonWould() {
        assertEquals("1 second", describeWait(0.seconds))
        assertEquals("45 seconds", describeWait(45.seconds))
        assertEquals("1 minute", describeWait(60.seconds))
        assertEquals("2 minutes", describeWait(61.seconds))
        assertEquals("1 hour", describeWait(60.minutes))
        assertEquals("Too many attempts from your network. Try again in 2 minutes.", AuthRefusal.RateLimited.messageWith(90.seconds))
    }

    /** A35 (61), ui-login.md question 7: hosted `http://` only for private hosts (or with `HIKI_ALLOW_INSECURE=1`). */
    @Test
    fun hostedHttpOriginsMustBePrivate() {
        val directory = freshDataDirectory()
        for (origin in listOf("http://192.168.1.5:18740", "http://10.0.0.2", "http://172.20.1.1", "http://100.101.102.103", "http://hiki.local",
            "http://hiki.home.arpa", "http://localhost:18740", "http://127.0.0.1:18740", "http://[fd12::1]:8080")) {
            assertTrue(ServerConfig.isPrivateHttpOrigin(origin), origin)
            ServerConfig(dataDirectory = directory, publicOrigin = origin)
        }
        for (origin in listOf("http://hiki.example.com", "http://203.0.113.5", "http://172.32.0.1", "http://100.128.0.1", "http://[2001:db8::1]")) {
            assertFalse(ServerConfig.isPrivateHttpOrigin(origin), origin)
            assertFailsWith<IllegalArgumentException>(origin) { ServerConfig(dataDirectory = directory, publicOrigin = origin) }
            ServerConfig(dataDirectory = directory, publicOrigin = origin, allowInsecure = true)
        }
        ServerConfig(dataDirectory = directory, publicOrigin = "https://hiki.example.com")
    }
}
