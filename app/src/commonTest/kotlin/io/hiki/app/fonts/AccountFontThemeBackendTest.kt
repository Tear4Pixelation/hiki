package io.hiki.app.fonts

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.DevicePreferences
import io.hiki.core.accounts.AccountPreferences
import io.hiki.core.accounts.PreferencesPatch
import io.hiki.core.accounts.PreferencesResponse
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The font theme follows the account (ui-settings.md §2.1.1 "Follows the account"): cached per device and account,
 * synced through the account preferences, the first sync's migration both ways, account switches, system fonts kept
 * per device, the setup step per account.
 */
class AccountFontThemeBackendTest {
    /** One server's preferences per user; the last write it receives wins. */
    private class FakeServer {
        val users = HashMap<String, MutableMap<String, String>>()
        var version = 0L

        fun valuesOf(user: String): Map<String, String> = users[user].orEmpty()
    }

    /** One device's view of [server]: [accounts] maps this device's account keys to users. */
    private class FakeRemote(val server: FakeServer, val accounts: Map<String, String>) : AccountPreferencesRemote {
        var online = true
        var calls = 0

        override suspend fun fetch(accountKey: String): PreferencesAnswer {
            calls++
            if (!online) return PreferencesAnswer.Unavailable
            return PreferencesAnswer.Done(PreferencesResponse(server.valuesOf(accounts.getValue(accountKey)), server.version))
        }

        override suspend fun change(accountKey: String, patch: PreferencesPatch): PreferencesAnswer {
            calls++
            if (!online) return PreferencesAnswer.Unavailable
            if (patch.set.any { (key, value) -> AccountPreferences.refusalOf(key, value) != null }) return PreferencesAnswer.Refused
            val values = server.users.getOrPut(accounts.getValue(accountKey)) { LinkedHashMap() }
            values.putAll(patch.set)
            patch.remove.forEach(values::remove)
            server.version++
            return fetch(accountKey)
        }
    }

    private class Device(server: FakeServer, accounts: Map<String, String>, initial: Map<String, String> = emptyMap()) {
        val storage = InMemoryKeyValueStorage(initial)
        val remote = FakeRemote(server, accounts)

        fun backend(scope: TestScope) = AccountFontThemeBackend(DevicePreferences(storage), remote, scope.backgroundScope)
    }

    /** An existing install (gets Classic by the font plumbing's migration). */
    private val existingInstall = mapOf("ui.theme" to "dark")

    private val modern = FontRegistry.presets.first { it.id != FontRegistry.DEFAULT && it.id != FontRegistry.CLASSIC }.id
    private val other = FontRegistry.presets.last { it.id != modern && it.id != FontRegistry.DEFAULT && it.id != FontRegistry.CLASSIC }.id

    @Test
    fun anOfflineChangeIsCachedAppliedAtStartAndSyncedLater() = runTest {
        val server = FakeServer()
        val laptop = Device(server, mapOf("a1" to "maria"), existingInstall)
        laptop.remote.online = false
        val backend = laptop.backend(this)
        backend.useAccount("a1")
        runCurrent()
        assertEquals(FontThemeSetting.Classic, backend.current.value, "a new account on this device starts from the device's theme")
        backend.applyPreset(modern)
        runCurrent()
        assertEquals(modern, backend.current.value.presetId, "applies at once, offline")
        assertTrue(server.valuesOf("maria").isEmpty())

        // A restart, still offline: the account's cached theme, not the device's.
        val restarted = laptop.backend(this)
        restarted.useAccount("a1")
        runCurrent()
        assertEquals(modern, restarted.current.value.presetId)
        assertEquals(FontRegistry.CLASSIC, DevicePreferences(laptop.storage).fontTheme.value.presetId, "the device's own theme is untouched")

        laptop.remote.online = true
        assertTrue(restarted.sync("a1"))
        assertEquals(modern, server.valuesOf("maria")[AccountPreferences.FONT_THEME])
        assertNull(laptop.storage.read("account/a1/preferences.pending"), "nothing left to send")
    }

    @Test
    fun theFirstSyncUploadsThisDevicesThemeWhenTheAccountHasNone() = runTest {
        val server = FakeServer()
        val newInstall = Device(server, mapOf("a1" to "maria"))
        val backend = newInstall.backend(this)
        backend.useAccount("a1")
        runCurrent()
        assertEquals(FontRegistry.DEFAULT, server.valuesOf("maria")[AccountPreferences.FONT_THEME], "a new install's Default becomes the account's")
        assertNull(server.valuesOf("maria")[AccountPreferences.FONT_CHOSEN], "nothing was chosen yet")

        val existing = Device(server, mapOf("b7" to "felix"), existingInstall)
        existing.backend(this).useAccount("b7")
        runCurrent()
        assertEquals(FontRegistry.CLASSIC, server.valuesOf("felix")[AccountPreferences.FONT_THEME], "an existing install's Classic becomes the account's")
    }

    @Test
    fun theFirstSyncAdoptsTheAccountsTheme() = runTest {
        val server = FakeServer()
        server.users["maria"] = mutableMapOf(AccountPreferences.FONT_THEME to modern, AccountPreferences.FONT_CHOSEN to "true")
        val phone = Device(server, mapOf("p1" to "maria"), existingInstall)
        val backend = phone.backend(this)
        backend.useAccount("p1")
        assertFalse(backend.needsThemeChoice(), "unknown before the first sync: the step waits")
        runCurrent()
        assertEquals(modern, backend.current.value.presetId, "the account's theme, not this device's Classic")
        assertEquals(modern, server.valuesOf("maria")[AccountPreferences.FONT_THEME], "nothing uploaded over it")
        assertFalse(backend.needsThemeChoice(), "the account chose already: a second device skips the setup step")
        assertFalse(backend.themeChoiceNeeded.value)
        // Later changes from another device arrive with the next sync.
        server.users.getValue("maria")[AccountPreferences.FONT_THEME] = other
        backend.useAccount("p1")
        runCurrent()
        assertEquals(other, backend.current.value.presetId)
    }

    @Test
    fun theSetupStepShowsOncePerAccount() = runTest {
        val server = FakeServer()
        val laptop = Device(server, mapOf("a1" to "maria"))
        val backend = laptop.backend(this)
        backend.useAccount("a1")
        runCurrent()
        assertTrue(backend.needsThemeChoice(), "the account is known not to have chosen")
        assertTrue(backend.themeChoiceNeeded.value)
        backend.applyPreset(modern)
        backend.markThemeChosen()
        runCurrent()
        assertFalse(backend.needsThemeChoice())
        assertEquals("true", server.valuesOf("maria")[AccountPreferences.FONT_CHOSEN])

        val phone = Device(server, mapOf("p9" to "maria")).backend(this)
        phone.useAccount("p9")
        runCurrent()
        assertFalse(phone.needsThemeChoice(), "the second device skips it")
        assertEquals(modern, phone.current.value.presetId)
        // Local use on that phone still has its own, per device.
        phone.useAccount(null)
        assertTrue(phone.needsThemeChoice())
    }

    @Test
    fun switchingAccountsAppliesThatAccountsThemeAndLocalUseStaysPerDevice() = runTest {
        val server = FakeServer()
        server.users["maria"] = mutableMapOf(AccountPreferences.FONT_THEME to modern)
        server.users["felix"] = mutableMapOf(AccountPreferences.FONT_THEME to other)
        val laptop = Device(server, mapOf("a1" to "maria", "a2" to "felix"), existingInstall)
        val backend = laptop.backend(this)
        backend.useAccount("a1")
        runCurrent()
        assertEquals(modern, backend.current.value.presetId)
        backend.useAccount("a2")
        runCurrent()
        assertEquals(other, backend.current.value.presetId)
        // Offline, a switch still applies the cached theme at once.
        laptop.remote.online = false
        backend.useAccount("a1")
        assertEquals(modern, backend.current.value.presetId)
        // "This computer only": the device's theme, and changes there stay on the device.
        backend.useAccount(null)
        assertEquals(FontThemeSetting.Classic, backend.current.value)
        backend.applyPreset(FontRegistry.DEFAULT)
        assertEquals(FontRegistry.DEFAULT, DevicePreferences(laptop.storage).fontTheme.value.presetId)
        assertEquals(modern, server.valuesOf("maria")[AccountPreferences.FONT_THEME])
        assertEquals(other, server.valuesOf("felix")[AccountPreferences.FONT_THEME])
        backend.useAccount("a2")
        assertEquals(other, backend.current.value.presetId, "the account's theme again")
    }

    @Test
    fun systemFontsStayOnTheirDeviceAndTheRestSyncs() = runTest {
        val server = FakeServer()
        val laptop = Device(server, mapOf("a1" to "maria"))
        val backend = laptop.backend(this)
        backend.useAccount("a1")
        runCurrent()
        val base = FontSelection.of(FontRegistry.preset(modern)!!)
        val custom = base.copy(heading = FontChoice.System("Laptop Serif"), code = FontChoice.Catalog("jetbrains-mono"))
        backend.apply(custom)
        runCurrent()
        assertEquals(FontChoice.System("Laptop Serif"), backend.current.value.selection.heading, "this device draws its own font")
        val synced = server.valuesOf("maria").getValue(AccountPreferences.FONT_THEME)
        assertFalse("Laptop Serif" in synced, "the system font's name never leaves the device: $synced")
        assertTrue("heading=system:;" in synced && "body=${base.body.let { (it as FontChoice.Catalog).id }}" in synced, synced)

        // Another device of the account: the bundled parts arrive; the heading falls back as the plumbing does.
        val phone = Device(server, mapOf("p1" to "maria")).backend(this)
        phone.useAccount("p1")
        runCurrent()
        val onPhone = phone.current.value.selection
        assertEquals(base.body, onPhone.body)
        assertEquals(custom.weights, onPhone.weights)
        assertEquals(base.body, resolvedChoice(onPhone, FontRole.Heading) { it is FontChoice.Catalog }, "heading falls back to the body font")
        // The phone changes a weight: the laptop keeps its own system font for the heading.
        phone.setWeight(WeightRole.Body, 500)
        runCurrent()
        backend.useAccount("a1")
        runCurrent()
        assertEquals(FontChoice.System("Laptop Serif"), backend.current.value.selection.heading)
        assertEquals(500, backend.current.value.selection.weights.body)
    }

    @Test
    fun theLastWriteTheServerReceivesWins() = runTest {
        val server = FakeServer()
        val laptop = Device(server, mapOf("a1" to "maria"))
        val phone = Device(server, mapOf("p1" to "maria"))
        val onLaptop = laptop.backend(this)
        val onPhone = phone.backend(this)
        onLaptop.useAccount("a1")
        onPhone.useAccount("p1")
        runCurrent()
        laptop.remote.online = false
        phone.remote.online = false
        onLaptop.applyPreset(modern)
        onPhone.applyPreset(other)
        runCurrent()
        // The laptop comes online first, the phone second: the phone's write is the last the server received.
        laptop.remote.online = true
        assertTrue(onLaptop.sync("a1"))
        phone.remote.online = true
        assertTrue(onPhone.sync("p1"))
        assertEquals(other, server.valuesOf("maria")[AccountPreferences.FONT_THEME])
        assertTrue(onLaptop.sync("a1"))
        assertEquals(other, onLaptop.current.value.presetId, "the laptop adopts it on its next sync")
    }
}
