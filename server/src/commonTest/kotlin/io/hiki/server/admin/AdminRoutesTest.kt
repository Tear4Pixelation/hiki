package io.hiki.server.admin

import io.hiki.core.access.UserId
import io.hiki.server.AdminPanelKey
import io.hiki.server.SERVER_VERSION
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AdminResult
import io.hiki.server.accounts.AuthPages
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.IssuedLink
import io.hiki.server.accounts.ServerRole
import io.hiki.server.accounts.TwoFactorRequirement
import io.hiki.server.accounts.UserStatus
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.accounts.signInThroughLogin
import io.hiki.server.images.ImageFixtures
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * `/admin` (A31, ui-admin.md, ui-admin-merged.md): every page, dialog and action, and the refusals: non-admins get 404,
 * forms without their CSRF token 403, dangerous actions after 10 minutes "Confirm it's you" (and nothing changes until
 * the password is right). One admin area: the admin account (or a person still holding the server role) gets the
 * server's sections, an organization Owner or Admin theirs, at the same paths; the old `/admin/o/…` paths redirect.
 */
class AdminRoutesTest {
    private class Setup(val server: HostedServer, val admin: Browser, val builder: ApplicationTestBuilder) {
        val accounts get() = server.accounts(builder)
        val panel get() = builder.application.attributes[AdminPanelKey]

        suspend fun member(username: String, address: String = "192.0.2.40"): Pair<UserId, Browser> {
            val adminUser = accounts.userByUsername("admin")!!
            val created = assertIs<AdminResult.Done<Pair<io.hiki.server.accounts.User, IssuedLink>>>(
                accounts.admin.createAccount(username, username.replaceFirstChar { it.uppercase() }, ServerRole.User, Actor.Person(adminUser.id, null)),
            ).value
            val browser = builder.browser(address)
            browser.get(created.second.path)
            val joined = browser.post(created.second.path, mapOf("displayName" to username.replaceFirstChar { it.uppercase() }, "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
            assertEquals(303, joined.status.value, browser.lastBody)
            return created.first.id to browser
        }
    }

    private fun adminTest(body: suspend Setup.() -> Unit) = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        Setup(server, admin, this).body()
    }

    private val pages = Area.entries.map { it.path } + "/admin"

    /** The session's CSRF token (constant per session), read once from a page with forms. */
    private val tokens = HashMap<Browser, String>()

    private suspend fun Browser.send(path: String, fields: Map<String, String>): io.ktor.client.statement.HttpResponse {
        val token = tokens.getOrPut(this) { get("/admin/invites"); csrf }
        return post(path, fields, csrf = token)
    }

    @Test
    fun onlyServerAdminsSeeThePanel() = adminTest {
        val (memberId, member) = member("mira")
        val anonymous = builder.browser("192.0.2.99")
        for (path in pages + "/admin/users/${memberId.value}") {
            val signedOut = anonymous.get(path)
            assertEquals(HttpStatusCode.SeeOther, signedOut.status, path)
            assertTrue(signedOut.headers[HttpHeaders.Location]!!.startsWith("/admin/login?next="), "the admin area's own sign-in card: $path")
            assertEquals(HttpStatusCode.NotFound, member.get(path).status, "a user who isn't a server admin gets 404 on $path")
            assertFalse("Server administration" in member.lastBody)
        }
        // Writes: 404 before anything else, with or without a token of the member's own session.
        member.get("/account")
        val memberToken = member.csrf
        for (path in listOf("/admin/settings", "/admin/users", "/admin/backups", "/admin/users/${memberId.value}/role")) {
            assertEquals(HttpStatusCode.NotFound, member.post(path, mapOf("key" to "signupOpen", "value" to "true"), csrf = memberToken).status, path)
            assertEquals(HttpStatusCode.NotFound, anonymous.post(path, mapOf("key" to "signupOpen", "value" to "true"), csrf = null).status, path)
        }
        assertFalse(accounts.admin.signupSettings().open)
    }

    @Test
    fun aSignedInNonAdminCanSwitchAccountFromTheNotFoundPage() = adminTest {
        val (_, member) = member("mira")
        val notFound = member.get("/admin")
        assertEquals(HttpStatusCode.NotFound, notFound.status)
        val page = member.lastBody
        assertTrue("There’s nothing here, or you don’t have access to it." in page, page)
        assertTrue(">Mira<" in page && "@mira" in page, "names who is signed in: $page")
        assertTrue("""action="/logout"""" in page && """name="next" value="/admin"""" in page && "Switch account" in page, page)
        assertTrue("""href="/"""" in page && "Go to Hiki" in page && "Go to sign-in" !in page, page)
        assertTrue("form-action 'self'" in notFound.headers["Content-Security-Policy"].orEmpty())
        // Switch account: the session ends and sign-in comes back to /admin.
        val token = member.csrf
        assertEquals(HttpStatusCode.Forbidden, member.post("/logout", mapOf("next" to "/admin"), csrf = "forged").status, "CSRF still checked")
        val switched = member.post("/logout", mapOf("next" to "/admin"), csrf = token)
        assertEquals(HttpStatusCode.SeeOther, switched.status)
        assertEquals("/login?next=%2Fadmin", switched.headers[HttpHeaders.Location])
        val login = member.get("/login?next=%2Fadmin")
        assertEquals(HttpStatusCode.OK, login.status, "signed out, so /login shows the form")
        assertTrue("""name="next" value="/admin"""" in member.lastBody, member.lastBody)
        assertTrue(member.get("/admin").headers[HttpHeaders.Location]!!.startsWith("/admin/login?next="))
        // An absolute or protocol-relative next is refused: plain /login.
        for ((i, external) in listOf("https://evil.example/admin", "//evil.example/admin", "/\\evil.example").withIndex()) {
            val (_, other) = member("kai$i", "192.0.2.${50 + i}")
            other.get("/admin")
            val response = other.post("/logout", mapOf("next" to external), csrf = other.csrf)
            assertEquals("/login?m=signedOut", response.headers[HttpHeaders.Location], external)
        }
        // Without a session: "Go to sign-in" with next (and never an external one).
        val context = AuthPages.Context("Hiki", named = false, host = "hiki.test", iconUrl = null)
        val signedOut = AuthPages.notFound(context, signedIn = null, returnTo = "/admin").html
        assertTrue("""href="/login?next=%2Fadmin"""" in signedOut && "Go to sign-in" in signedOut && "Switch account" !in signedOut, signedOut)
        assertTrue("""href="/login"""" in AuthPages.notFound(context, signedIn = null, returnTo = "//evil.example").html)
    }

    @Test
    fun everyPageRendersUnderTheStrictPolicy() = adminTest {
        val (memberId, _) = member("tomas")
        for (path in pages + "/admin/users/${memberId.value}") {
            val response = admin.get(path)
            assertEquals(HttpStatusCode.OK, response.status, "$path: ${admin.lastBody.take(300)}")
            val policy = response.headers["Content-Security-Policy"].orEmpty()
            assertTrue("script-src 'sha256-" in policy && "style-src 'self'" in policy && "frame-ancestors 'none'" in policy, policy)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            val html = admin.lastBody
            assertTrue(AdminAssets.script.path in html && AdminAssets.scriptIntegrity in html, "the one script, by hash")
            assertFalse(" style=\"" in html, "$path has an inline style (the CSP refuses it)")
            assertFalse(Regex("<script(?![^>]*\\ssrc=)").containsMatchIn(html), "$path has an inline script")
            assertTrue("aria-current=\"page\"" in html, "$path marks its area")
        }
        assertTrue("show-pane" !in admin.get("/admin").let { admin.lastBody.substringBefore("<div class=\"app\">") }, "/admin lists first on a phone")
        // The static files: public, immutable, the script's bytes match the hash.
        val script = admin.get(AdminAssets.script.path)
        assertEquals(HttpStatusCode.OK, script.status)
        assertTrue("immutable" in script.headers[HttpHeaders.CacheControl].orEmpty())
        assertEquals(HttpStatusCode.OK, admin.get(AdminAssets.stylesheet.path).status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/admin/assets/admin.000000000000.js").status)
    }

    @Test
    fun everyDialogRendersAsAPageState() = adminTest {
        val (memberId, _) = member("ada")
        val user = "/admin/users/${memberId.value}"
        val dialogs = listOf(
            "/admin/users?dialog=create", "/admin/users?dialog=invite", "/admin/invites?dialog=invite", "$user?dialog=rename",
            "$user?dialog=disable", "$user?dialog=sign-out", "$user?dialog=reset-link", "$user?dialog=delete", "$user?dialog=reset-2fa",
            "/admin/backups?dialog=upload", "/admin/backups?dialog=retention", "/admin/owners?dialog=make-owner",
            "/admin/owners?dialog=make-owner&user=${memberId.value}", "/admin/security?dialog=revoke-all-agents", "$user?dialog=revoke-agent-keys",
            "/admin/sessions?dialog=sign-out&user=${memberId.value}",
        )
        for (path in dialogs) {
            assertEquals(HttpStatusCode.OK, admin.get(path).status, path)
            assertTrue("role=\"dialog\"" in admin.lastBody, "$path shows its dialog")
        }
        val backup = panel.backups.backUp(io.hiki.server.admin.backups.BackupKind.Manual, Actor.System)
        for (name in listOf("restore", "download", "delete-backup")) {
            assertEquals(HttpStatusCode.OK, admin.get("/admin/backups?dialog=$name&backup=${backup.id}").status, name)
            assertTrue("role=\"dialog\"" in admin.lastBody, name)
        }
        // Unknown dialogs and ids: the page alone.
        admin.get("/admin/backups?dialog=restore&backup=../../etc")
        assertFalse("role=\"dialog\"" in admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, admin.get("/admin/users/not-a-user").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/admin/nothing").status)
    }

    /** RTC R3's kill switch (docs/rtc.md §0): About this server → Live editing, stored, applied at once, audited. */
    @Test
    fun theLiveEditingSwitchIsStoredAndAppliedAtOnce() = adminTest {
        val live = assertNotNull(panel.sockets?.liveSwitch)
        assertTrue(live.enabled.value)
        admin.get("/admin/about")
        assertTrue("Live editing" in admin.lastBody, admin.lastBody.take(300))
        assertEquals(HttpStatusCode.SeeOther, admin.post("/admin/settings", mapOf("key" to "liveEditing", "value" to "false")).status)
        assertFalse(live.enabled.value)
        assertEquals("false", accounts.database.transaction { setting(io.hiki.server.LiveSwitch.SETTING) })
        admin.get("/admin/about")
        assertEquals(HttpStatusCode.SeeOther, admin.post("/admin/settings", mapOf("key" to "liveEditing", "value" to "true")).status)
        assertTrue(live.enabled.value)
    }

    @Test
    fun formsWithoutTheirTokenChangeNothing() = adminTest {
        admin.get("/admin/invites")
        assertEquals(HttpStatusCode.Forbidden, admin.post("/admin/settings", mapOf("key" to "signupApproval", "value" to "true"), csrf = null).status)
        assertEquals(HttpStatusCode.Forbidden, admin.post("/admin/settings", mapOf("key" to "signupApproval", "value" to "true"), csrf = "forged").status)
        assertFalse(accounts.admin.signupSettings().approval)
        assertEquals(HttpStatusCode.Forbidden, admin.post("/admin/users", mapOf("username" to "eve", "displayName" to "Eve"), csrf = null).status)
        assertEquals(null, accounts.userByUsername("eve"))
        assertEquals(HttpStatusCode.Forbidden, admin.post("/admin/backups", emptyMap(), csrf = null).status)
        assertTrue(panel.backups.list().isEmpty())
    }

    @Test
    fun dangerousActionsAskToConfirmItsYouAfterTenMinutes() = adminTest {
        val (memberId, _) = member("noor")
        val user = "/admin/users/${memberId.value}"
        server.clock.advance(11.minutes)
        admin.get("/admin/invites")
        // The switch posts; the answer is the "Confirm it's you" dialog carrying the switch's fields, and nothing changed.
        val stale = admin.send("/admin/settings", mapOf("key" to "signupOpen", "value" to "true"))
        assertEquals(HttpStatusCode.Forbidden, stale.status)
        assertTrue("Confirm it’s you" in admin.lastBody && "name=\"value\" value=\"true\"" in admin.lastBody, admin.lastBody.take(400))
        assertFalse(accounts.admin.signupSettings().open)
        val wrong = admin.send("/admin/settings", mapOf("key" to "signupOpen", "value" to "true", "reauthPassword" to "not the password"))
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertFalse(accounts.admin.signupSettings().open)
        val confirmed = admin.send("/admin/settings", mapOf("key" to "signupOpen", "value" to "true", "reauthPassword" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, confirmed.status, admin.lastBody.take(300))
        assertTrue(accounts.admin.signupSettings().open)
        assertTrue(accounts.admin.auditEvents(10).any { it.action == "settings.changed" })
        // The snackbar offers Undo: the previous value, posted back.
        admin.follow(confirmed)
        assertTrue("Saved" in admin.lastBody && "Undo" in admin.lastBody)
        // A dialog of a dangerous action asks first, then comes back to itself.
        server.clock.advance(11.minutes)
        admin.get("$user?dialog=delete")
        assertTrue("Confirm it’s you" in admin.lastBody && "action=\"/admin/reauth\"" in admin.lastBody)
        val back = admin.send("/admin/reauth", mapOf("next" to "$user?dialog=delete", "reauthPassword" to GOOD_PASSWORD))
        assertEquals("$user?dialog=delete", back.headers[HttpHeaders.Location])
        admin.follow(back)
        assertTrue("Delete Noor’s account?" in admin.lastBody, admin.lastBody.take(300))
        // And the 2FA requirement (a dangerous setting).
        server.clock.advance(11.minutes)
        admin.get("/admin/security")
        assertEquals(HttpStatusCode.Forbidden, admin.send("/admin/settings", mapOf("key" to "requireTwoFactor", "value" to "Admins")).status)
        assertEquals(TwoFactorRequirement.Nobody, accounts.admin.identitySettings().requireTwoFactor)
        admin.send("/admin/settings", mapOf("key" to "requireTwoFactor", "value" to "Admins", "reauthPassword" to GOOD_PASSWORD))
        assertEquals(TwoFactorRequirement.Admins, accounts.admin.identitySettings().requireTwoFactor)
    }

    @Test
    fun accountsInvitesAndSignUps() = adminTest {
        admin.get("/admin/users?dialog=create")
        val created = admin.send("/admin/users", mapOf("username" to "felix", "displayName" to "Felix"))
        assertEquals(HttpStatusCode.OK, created.status)
        assertTrue("/setup/" in admin.lastBody && "Setup link" in admin.lastBody, "the setup link, shown once")
        val felix = assertNotNull(accounts.userByUsername("felix"))
        admin.get("/admin/users?dialog=create")
        assertEquals(HttpStatusCode.Conflict, admin.send("/admin/users", mapOf("username" to "felix", "displayName" to "Again")).status)
        assertTrue("taken" in admin.lastBody)
        assertEquals(HttpStatusCode.UnprocessableEntity, admin.send("/admin/users", mapOf("username" to "x", "displayName" to "X")).status)
        // Rename, search and the chips.
        admin.get("/admin/users/${felix.id.value}?dialog=rename")
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/users/${felix.id.value}/name", mapOf("displayName" to "Felix Brandt")).status)
        assertEquals("Felix Brandt", accounts.user(felix.id)!!.displayName)
        admin.get("/admin/users?q=brandt")
        assertTrue("Felix Brandt" in admin.lastBody && "The Admin" !in admin.lastBody.substringAfter("<ul class=\"clist\" data-filter-list"))
        admin.get("/admin/users?filter=owners")
        assertTrue("Felix Brandt" !in admin.lastBody.substringAfter("data-filter-list") && "The Admin" in admin.lastBody, "Owners only: ${admin.lastBody.take(300)}")
        // Invites: create (shown once), list, revoke.
        admin.get("/admin/invites?dialog=invite")
        assertEquals(HttpStatusCode.OK, admin.send("/admin/invites", mapOf("username" to "", "days" to "1", "back" to "/admin/invites")).status)
        assertTrue("/invite/" in admin.lastBody && "Invite link ready" in admin.lastBody)
        val invite = accounts.admin.listInvites().single()
        admin.get("/admin/invites")
        assertTrue("Any username" in admin.lastBody)
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/invites/${invite.id}/revoke", emptyMap()).status)
        assertTrue(accounts.admin.listInvites().isEmpty())
        assertEquals(HttpStatusCode.NotFound, admin.send("/admin/invites/${invite.id}/revoke", emptyMap()).status)
        // Open sign-up with approval; a sign-up waits; approve it.
        admin.get("/admin/invites")
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/settings", mapOf("key" to "signupOpen", "value" to "true")).status)
        admin.get("/admin/invites")
        admin.send("/admin/settings", mapOf("key" to "signupApproval", "value" to "true"))
        assertTrue(accounts.admin.signupSettings().let { it.open && it.approval })
        val stranger = builder.browser("192.0.2.77")
        stranger.get("/signup")
        stranger.post("/signup", mapOf("username" to "lena", "displayName" to "Lena", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        val lena = assertNotNull(accounts.userByUsername("lena"))
        assertEquals(UserStatus.Pending, lena.status)
        admin.get("/admin")
        assertTrue("1 sign-up waiting for approval." in admin.lastBody, "the Overview's banner")
        admin.get("/admin/invites")
        assertTrue("Lena" in admin.lastBody && "class=\"badge\"" in admin.lastBody, "the sidebar's error badge")
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/signups/${lena.id.value}/approve", emptyMap()).status)
        assertEquals(UserStatus.Active, accounts.user(lena.id)!!.status)
        val actions = accounts.admin.auditEvents(50).map { it.action }
        for (action in listOf("account.created", "user.renamed", "invite.created", "invite.revoked", "settings.changed", "signup.approved")) assertTrue(action in actions, action)
    }

    @Test
    fun theLastAdminAndYourselfAreProtected() = adminTest {
        val self = accounts.userByUsername("admin")!!
        admin.get("/admin/users/${self.id.value}")
        assertTrue("only Owner" in admin.lastBody && "Make someone else Owner first" in admin.lastBody, "the setup's admin is the only Owner")
        assertEquals(HttpStatusCode.NotFound, admin.send("/admin/users/${self.id.value}/role", mapOf("key" to "role", "value" to "false")).status, "M9.7: no server role for people")
        assertEquals(HttpStatusCode.Conflict, admin.send("/admin/users/${self.id.value}/disable", emptyMap()).status)
        assertEquals(HttpStatusCode.Conflict, admin.send("/admin/users/${self.id.value}/delete", emptyMap()).status)
        assertEquals(UserStatus.Active, accounts.user(self.id)!!.status)
    }

    @Test
    fun sessionsDisableAndDelete() = adminTest {
        val (memberId, member) = member("kai", "192.0.2.41")
        assertEquals(HttpStatusCode.OK, member.get("/account").status)
        val sessionId = accounts.sessions.listFor(memberId, null).single().sessionId
        admin.get("/admin/sessions")
        assertTrue("Kai" in admin.lastBody)
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/sessions/$sessionId/revoke", emptyMap()).status)
        assertEquals(HttpStatusCode.SeeOther, member.get("/account").status, "signed out")
        assertEquals(HttpStatusCode.NotFound, admin.send("/admin/sessions/$sessionId/revoke", emptyMap()).status)
        signInThroughLogin(member, "kai")
        admin.get("/admin/users/${memberId.value}")
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/users/${memberId.value}/disable", emptyMap()).status)
        assertEquals(UserStatus.Disabled, accounts.user(memberId)!!.status)
        assertEquals(HttpStatusCode.SeeOther, member.get("/account").status)
        admin.get("/admin/users/${memberId.value}")
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/users/${memberId.value}/enable", emptyMap()).status)
        assertEquals(UserStatus.Active, accounts.user(memberId)!!.status)
        admin.get("/admin/users/${memberId.value}")
        val link = admin.send("/admin/users/${memberId.value}/reset-link", emptyMap())
        assertEquals(HttpStatusCode.OK, link.status)
        assertTrue("/reset/" in admin.lastBody)
        admin.get("/admin/users/${memberId.value}")
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/users/${memberId.value}/delete", emptyMap()).status)
        assertEquals(UserStatus.Deleted, accounts.user(memberId)!!.status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/admin/users/${memberId.value}").status)
    }

    /** A member made an Owner by the admin account (through the seam), with their own browser. */
    private suspend fun Setup.owner(username: String, address: String): Pair<UserId, Browser> {
        val (ownerId, browser) = member(username, address)
        val adminUser = accounts.userByUsername("admin")!!
        assertIs<AdminChange.Done>(panel.directory.makeOwner(Actor.Person(adminUser.id, null), ownerId, null))
        return ownerId to browser
    }

    @Test
    fun serverNameAndImageAreTheOwnersReadOnlyForTheAdminAccount() = adminTest {
        // The admin account: About shows them read-only; the forms aren't its.
        admin.get("/admin/about")
        assertTrue("set by its Owners" in admin.lastBody && "?dialog=name" !in admin.lastBody, admin.lastBody.take(300))
        assertEquals(HttpStatusCode.NotFound, admin.send("/admin/server/name", mapOf("serverName" to "Hiki at home")).status)
        // An Owner: Settings → Name and Image.
        val (_, owner) = owner("olga", "192.0.2.60")
        assertEquals(HttpStatusCode.OK, owner.get("/admin/settings?dialog=rename").status, owner.lastBody.take(300))
        assertEquals(HttpStatusCode.UnprocessableEntity, owner.post("/admin/server/name", mapOf("serverName" to "")).status)
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/server/name", mapOf("serverName" to "Hiki at home")).status, owner.lastBody.take(300))
        owner.get("/api/v1/health")
        assertTrue("\"name\":\"Hiki at home\"" in owner.lastBody)
        assertEquals("Hiki at home", panel.directory.organization()?.name, "the organization is renamed with the server")
        owner.get("/admin/settings?dialog=image")
        val saved = owner.postMultipart("/admin/server/image", emptyMap(), "icon.hikirgba", io.hiki.server.images.IconFixtures.halves)
        assertEquals(HttpStatusCode.SeeOther, saved.status, owner.lastBody.take(300))
        assertNotNull(accounts.serverIcon?.current())
        owner.get("/admin/settings?dialog=image")
        assertEquals(HttpStatusCode.UnprocessableEntity, owner.postMultipart("/admin/server/image", emptyMap(), "icon.gif", ImageFixtures.gif).status)
        owner.get("/admin/settings")
        assertTrue("/server-icon?v=" in owner.lastBody, "the sidebar's identity shows the image")
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/server/image/remove", emptyMap()).status)
        assertEquals(null, accounts.serverIcon?.current())
        assertTrue(accounts.admin.auditEvents(20).count { it.action == "server.iconChanged" } == 2)
        // A member who isn't an Owner or Admin: nothing.
        val (_, member) = member("mira", "192.0.2.61")
        member.get("/account")
        assertEquals(HttpStatusCode.NotFound, member.post("/admin/server/name", mapOf("serverName" to "Mine"), csrf = member.csrf).status)
    }

    /**
     * The sidebar's account row (the roadmap's "Admin Panel Account Switching and Indication"): the version line above
     * the signed-in account's name, its menu with Go to Hiki, Switch account and Sign out; no unlabelled x button.
     */
    private fun assertAccountRow(page: String, name: String, username: String, signOutPath: String) {
        val foot = page.substringAfter("""<div class="rail-foot">""").substringBefore("</nav>")
        assertTrue("""class="rail-version"""" in foot && SERVER_VERSION in foot.substringBefore("user-row"), "the version above the account: $foot")
        assertTrue("""<span class="user-name">$name</span>""" in foot, "the account's name: $foot")
        assertTrue("Account menu" in foot && """aria-haspopup="menu"""" in foot, "the row opens the account menu")
        assertTrue(Regex("""<a href="/" role="menuitem"[^>]*>.*?Go to Hiki""").containsMatchIn(foot), "Go to Hiki: $foot")
        val forms = foot.split("<form ").drop(1).map { form -> form.substringBefore("</form>") }
        val switchForm = assertNotNull(forms.singleOrNull { "Switch account" in it }, "Switch account: $foot")
        assertTrue("""action="$signOutPath"""" in switchForm && """name="next" value="/admin"""" in switchForm, "Switch account signs out, then signs in for /admin: $switchForm")
        assertTrue("Signed in as @$username" in switchForm, "the username")
        val signOutForm = assertNotNull(forms.singleOrNull { "Sign out" in it }, "Sign out: $foot")
        assertTrue("""action="$signOutPath"""" in signOutForm && "name=\"next\"" !in signOutForm, "Sign out: $signOutForm")
        for (gone in listOf("Back to Hiki", "ibtn sm")) assertFalse(gone in foot, "no x button ($gone)")
    }

    @Test
    fun switchAccountSignsOutAndOpensTheSignInCard() = adminTest {
        // The admin account: its own cookie ends; the admin sign-in card continues to /admin.
        admin.get("/admin/overview")
        val adminSwitch = admin.post("/admin/logout", mapOf("next" to "/admin"))
        assertEquals(HttpStatusCode.SeeOther, adminSwitch.status)
        assertEquals("/admin/login?next=%2Fadmin", adminSwitch.headers[HttpHeaders.Location])
        // The person who set the server up stays signed in in this browser (their own cookie): the organization's pages.
        admin.get("/admin")
        assertFalse("Server administration" in admin.lastBody, "the admin account is signed out")
        // A person (an Owner): their session ends; the sign-in card continues to /admin.
        val (_, owner) = owner("olga", "192.0.2.60")
        owner.get("/admin")
        val ownerSwitch = owner.post("/logout", mapOf("next" to "/admin"))
        assertEquals(HttpStatusCode.SeeOther, ownerSwitch.status)
        assertEquals("/login?next=%2Fadmin", ownerSwitch.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.SeeOther, owner.get("/admin").status, "the Owner is signed out")
    }

    @Test
    fun oneFrameWhoseSectionsTheViewerDecides() = adminTest {
        val (_, owner) = owner("olga", "192.0.2.60")
        // The admin account: its sections, its identity and Sign out; no scope switcher, no organization pages.
        admin.get("/admin/overview")
        val adminPage = admin.lastBody
        for (label in listOf("Accounts", "Owners", "Sign-up &amp; invites", "Backups", "Storage", "Sign-in &amp; 2FA", "Server logs", "About this server")) assertTrue(">$label<" in adminPage, label)
        for (label in listOf(">People<", ">Groups<", ">Agents<", ">Who has access<", "Share links")) assertFalse(label in adminPage, label)
        assertTrue("Server administration" in adminPage && """action="/admin/logout"""" in adminPage && "Sign out" in adminPage, "the admin account's sidebar")
        assertAccountRow(adminPage, name = "Admin", username = "serveradmin", signOutPath = "/admin/logout")
        assertTrue("user-avatar icon-avatar" in adminPage, "the admin account's avatar is its icon")
        assertFalse("scopeBtn" in adminPage || "unfold_more" in adminPage, "no scope switcher")
        for (path in OrgArea.entries.filter { area -> Area.entries.none { it.slug == area.slug } }.map { it.path }) {
            assertEquals(HttpStatusCode.NotFound, admin.get(path).status, "the admin account doesn't get $path")
        }
        // An Owner: the organization's sections at the same paths.
        for (area in OrgArea.entries) {
            assertEquals(HttpStatusCode.OK, owner.get(area.path).status, "${area.path}: ${owner.lastBody.take(300)}")
            assertTrue("aria-current=\"page\"" in owner.lastBody && " style=\"" !in owner.lastBody, area.path)
        }
        owner.get("/admin")
        val ownerPage = owner.lastBody
        for (label in listOf("People", "Groups", "Invite links", "Workspaces", "Share links", "Who has access", "Agents", "Settings", "Audit log")) assertTrue(">$label<" in ownerPage, label)
        assertTrue("Organization · Owner" in ownerPage && "Server administration" !in ownerPage, "the Owner's identity")
        assertAccountRow(ownerPage, name = "Olga", username = "olga", signOutPath = "/logout")
        assertTrue("""<span class="user-avatar"><b>O</b></span>""" in ownerPage, "a person's avatar is their initial")
        for (path in Area.entries.filter { area -> OrgArea.entries.none { it.slug == area.slug } }.map { it.path } + "/admin/users/${accounts.userByUsername("admin")!!.id.value}") {
            assertEquals(HttpStatusCode.NotFound, owner.get(path).status, "an Owner doesn't get $path")
        }
        assertEquals(HttpStatusCode.NotFound, owner.post("/admin/backups", emptyMap()).status)
        // The Overview is each viewer's own: server health for the admin account, the organization for an Owner.
        admin.get("/admin")
        assertTrue("Server health" in admin.lastBody)
        assertTrue("Server health" !in ownerPage && "Recent activity" in ownerPage)
        // The old organization paths redirect, for bookmarks; only to this server's paths.
        val orgId = panel.directory.organization()!!.id.value
        for ((old, new) in listOf("/admin/o/$orgId" to "/admin", "/admin/o/$orgId/members" to "/admin/people?filter=members", "/admin/o/$orgId/blocked" to "/admin/people?filter=blocked", "/admin/o/$orgId/settings?dialog=rename" to "/admin/settings?dialog=rename")) {
            val moved = owner.get(old)
            assertEquals(HttpStatusCode.SeeOther, moved.status, old)
            assertEquals(new, moved.headers[HttpHeaders.Location], old)
        }
        assertEquals(HttpStatusCode.NotFound, owner.get("/admin/o/$orgId/%2F%2Fevil.example").status)
    }

    @Test
    fun ownersAreNeverFewerThanOne() = adminTest {
        val adminUser = accounts.userByUsername("admin")!!
        val (miraId, _) = member("mira", "192.0.2.62")
        // One Owner: Remove is disabled with its reason, and a banner asks for a second one.
        admin.get("/admin/owners")
        val page = admin.lastBody
        assertTrue("The Admin is the only Owner" in page && "Make someone else Owner first" in page && "Make someone an Owner" in page, page)
        assertTrue(Regex("""<button type="button" class="btn text" disabled title="Make someone else Owner first"[^>]*>Remove Owner""").containsMatchIn(page), "Remove Owner disabled")
        assertEquals(HttpStatusCode.Conflict, admin.send("/admin/owners/${adminUser.id.value}/remove", mapOf("value" to "admin")).status)
        assertEquals(listOf(adminUser.id), panel.directory.owners().map { it.id })
        // The only Owner's account can't be disabled or deleted.
        admin.get("/admin/users/${adminUser.id.value}")
        assertTrue("only Owner" in admin.lastBody)
        // Make Mira an Owner: the picker, the confirmation, Confirm it's you.
        admin.get("/admin/owners?dialog=make-owner")
        assertTrue("Make someone an Owner" in admin.lastBody && "Mira" in admin.lastBody, admin.lastBody.take(400))
        admin.get("/admin/owners?dialog=make-owner&user=${miraId.value}")
        assertTrue("Make Mira an Owner?" in admin.lastBody && "You’ll confirm it’s you first." in admin.lastBody, admin.lastBody.take(400))
        server.clock.advance(11.minutes)
        assertEquals(HttpStatusCode.Forbidden, admin.send("/admin/owners", mapOf("user" to miraId.value)).status)
        assertTrue("Confirm it’s you" in admin.lastBody)
        assertEquals(1, panel.directory.owners().size)
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/owners", mapOf("user" to miraId.value, "reauthPassword" to GOOD_PASSWORD)).status, admin.lastBody.take(300))
        assertEquals(setOf(adminUser.id, miraId), panel.directory.owners().map { it.id }.toSet())
        // Two Owners: either can go; the setup's admin becomes an Admin of the organization.
        admin.get("/admin/owners?dialog=remove-owner&user=${adminUser.id.value}")
        assertTrue("Remove The Admin as Owner?" in admin.lastBody && "Mira stays Owner." in admin.lastBody, admin.lastBody.take(400))
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/owners/${adminUser.id.value}/remove", mapOf("value" to "admin")).status)
        assertEquals(listOf(miraId), panel.directory.owners().map { it.id })
        assertEquals(io.hiki.core.access.OrgRole.Admin, panel.directory.organizationRoles()[adminUser.id])
        // Mira is now the only Owner: her account's Disable and Delete are refused.
        admin.get("/admin/users/${miraId.value}")
        assertTrue("Mira is" in admin.lastBody && "only Owner" in admin.lastBody, admin.lastBody.take(400))
        assertEquals(HttpStatusCode.Conflict, admin.send("/admin/users/${miraId.value}/disable", emptyMap()).status)
        assertEquals(HttpStatusCode.Conflict, admin.send("/admin/users/${miraId.value}/delete", mapOf("reauthPassword" to GOOD_PASSWORD)).status)
        assertEquals(UserStatus.Active, accounts.user(miraId)!!.status)
    }

    @Test
    fun ownersManageOwnersInPeopleAndAdminsSeeThemReadOnly() = adminTest {
        val (olgaId, olga) = owner("olga", "192.0.2.63")
        val (benId, ben) = member("ben", "192.0.2.64")
        olga.get("/admin/people")
        assertTrue("Make someone an Owner" in olga.lastBody && "Remove Owner" in olga.lastBody, olga.lastBody.take(400))
        for (chip in listOf("Owners &amp; Admins", "Members", "Guests", "Blocked")) assertTrue(chip in olga.lastBody, chip)
        // Ben becomes an Admin through the role menu; as an Admin he sees the Owners read-only.
        assertEquals(HttpStatusCode.SeeOther, olga.post("/admin/members/${benId.value}/role", mapOf("value" to "admin")).status, olga.lastBody.take(300))
        ben.get("/admin/people")
        assertEquals(HttpStatusCode.OK, ben.get("/admin/people").status)
        assertTrue("Only Owners make or remove Owners" in ben.lastBody && "Remove Owner" !in ben.lastBody && "?dialog=make-owner\"" !in ben.lastBody, ben.lastBody.take(400))
        assertEquals(HttpStatusCode.Forbidden, ben.post("/admin/owners", mapOf("user" to benId.value, "reauthPassword" to GOOD_PASSWORD)).status)
        assertFalse(panel.directory.owners().any { it.id == benId })
        // Olga makes Ben an Owner (Confirm it's you), then steps down herself.
        olga.get("/admin/people?dialog=make-owner&user=${benId.value}")
        assertTrue("Make Ben an Owner?" in olga.lastBody)
        server.clock.advance(11.minutes)
        assertEquals(HttpStatusCode.Forbidden, olga.post("/admin/owners", mapOf("user" to benId.value)).status)
        assertEquals(HttpStatusCode.SeeOther, olga.post("/admin/owners", mapOf("user" to benId.value, "reauthPassword" to GOOD_PASSWORD)).status, olga.lastBody.take(300))
        olga.get("/admin/people?dialog=remove-owner&user=${olgaId.value}")
        assertTrue("Step down as Owner?" in olga.lastBody, olga.lastBody.take(300))
        assertEquals(HttpStatusCode.SeeOther, olga.post("/admin/owners/${olgaId.value}/remove", mapOf("value" to "member")).status, olga.lastBody.substringAfter("role=\"alert\"").take(300))
        assertEquals(io.hiki.core.access.OrgRole.Member, panel.directory.organizationRoles()[olgaId])
        assertEquals(HttpStatusCode.NotFound, olga.get("/admin").status, "a Member has no admin area")
    }

    @Test
    fun agentsOverviewAndRevokingKeys() = adminTest {
        val (_, owner) = owner("olga", "192.0.2.65")
        owner.get("/admin/agents")
        assertTrue("No agents yet" in owner.lastBody, owner.lastBody.take(400))
        val (miraId, _) = member("mira", "192.0.2.66")
        val created = accounts.agents.create(miraId, "Claude", "Claude Code", io.hiki.core.accounts.AgentKeyExpiries.NEVER, Actor.Person(miraId, null))
        assertIs<io.hiki.server.accounts.AgentChange.Done<*>>(created)
        accounts.agents.create(miraId, "Cursor", "Laptop", io.hiki.core.accounts.AgentKeyExpiries.DAYS_30, Actor.Person(miraId, null))
        val agents = panel.directory.agents()
        assertEquals(2, agents.size)
        // Grouped by person: Mira's two agents, counts only, Revoke keys and Revoke all.
        owner.get("/admin/agents")
        val page = owner.lastBody
        assertTrue("Mira" in page && "· 2 agents, 2 keys, 0 connections" in page && "Claude" in page && "Cursor" in page && "Revoke all" in page && "Revoke keys" in page, page)
        // M9.8 (ui-oauth.md screen 6): an OAuth connection counts, names its checked domain, and Revoke all covers it.
        val cursor = agents.first { it.name == "Cursor" }
        accounts.database.transaction {
            execute(
                """INSERT INTO oauth_connections(id, agent_id, client_id, client_name, client_host, redirect_host, scope, created_at)
                   VALUES ('connection-1', ?, 'https://claude.ai/oauth/mcp-client-metadata', 'Claude', 'claude.ai', 'claude.ai', 'hiki:read', 0)""",
                cursor.agentId,
            )
        }
        owner.get("/admin/agents")
        assertTrue("· 2 agents, 2 keys, 1 connection" in owner.lastBody && "Connected via claude.ai" in owner.lastBody && "Disconnect and revoke keys" in owner.lastBody, owner.lastBody)
        owner.get("/admin/agents?dialog=revoke-person&user=${miraId.value}")
        assertTrue("Revoke all of Mira’s agent keys and connections?" in owner.lastBody && "Revoke 2 keys and 1 connection" in owner.lastBody, owner.lastBody.take(600))
        val claude = agents.first { it.name == "Claude" }
        owner.get("/admin/agents?dialog=revoke-agent&agent=${claude.agentId}")
        assertTrue("Revoke Mira’s Claude keys?" in owner.lastBody && "Claude Code" in owner.lastBody, owner.lastBody.take(400))
        val revoked = owner.post("/admin/agents/${claude.agentId}/revoke", emptyMap())
        assertEquals(HttpStatusCode.SeeOther, revoked.status)
        assertEquals("/admin/agents?m=keysRevoked&n=1", revoked.headers[HttpHeaders.Location])
        assertEquals(1, panel.directory.agents().sumOf { it.keys.size })
        // The admin account: Revoke all agent keys (Confirm it's you); there's no Agents page.
        admin.get("/admin/security")
        assertTrue("1 key of 2 agents" in admin.lastBody && "Revoke all agent keys" in admin.lastBody, admin.lastBody.take(400))
        admin.get("/admin/security?dialog=revoke-all-agents")
        assertTrue("Revoke every agent key on this server?" in admin.lastBody)
        server.clock.advance(11.minutes)
        assertEquals(HttpStatusCode.Forbidden, admin.send("/admin/agent-keys/revoke-all", emptyMap()).status)
        assertEquals(1, panel.directory.agents().sumOf { it.keys.size })
        assertEquals(HttpStatusCode.SeeOther, admin.send("/admin/agent-keys/revoke-all", mapOf("reauthPassword" to GOOD_PASSWORD)).status)
        assertEquals(0, panel.directory.agents().sumOf { it.keys.size })
        assertEquals(2, panel.directory.agents().size, "the agents stay; only their keys stop")
        assertEquals(HttpStatusCode.NotFound, admin.get("/admin/agents").status)
    }

    @Test
    fun pendingSignUpsWrapTheirTwoButtons() = adminTest {
        admin.get("/admin/invites")
        admin.send("/admin/settings", mapOf("key" to "signupOpen", "value" to "true"))
        admin.get("/admin/invites")
        admin.send("/admin/settings", mapOf("key" to "signupApproval", "value" to "true"))
        val stranger = builder.browser("192.0.2.78")
        stranger.get("/signup")
        stranger.post("/signup", mapOf("username" to "lena", "displayName" to "Lena", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        admin.get("/admin/invites")
        val row = admin.lastBody.substringAfter("Waiting for approval").substringBefore("</li>")
        assertTrue("class=\"citem tall acts2\"" in row && row.indexOf(">Reject<") < row.indexOf(">Approve<"), row)
    }

    @Test
    fun auditLogAndServerLogs() = adminTest {
        admin.get("/admin/invites")
        admin.send("/admin/settings", mapOf("key" to "adminsMayInvite", "value" to "false"))
        admin.get("/admin/audit?category=Settings")
        assertTrue("settings.changed" in admin.lastBody && "account.setupCompleted" !in admin.lastBody, admin.lastBody.take(200))
        admin.get("/admin/audit")
        assertTrue("account.setupCompleted" in admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.get("/admin/logs").status)
        // Backup settings: hour, retention, the switch.
        admin.get("/admin/backups")
        admin.send("/admin/settings", mapOf("key" to "backupHour", "value" to "5"))
        admin.get("/admin/backups")
        admin.send("/admin/settings", mapOf("key" to "retention", "keepDaily" to "3", "keepWeekly" to "1"))
        val schedule = panel.backups.schedule()
        assertEquals(5, schedule.hour)
        assertEquals(3, schedule.keepDaily)
        assertEquals(1, schedule.keepWeekly)
        admin.get("/admin/backups")
        assertEquals(HttpStatusCode.BadRequest, admin.send("/admin/settings", mapOf("key" to "backupHour", "value" to "25")).status)
        admin.get("/admin/backups")
        assertEquals(HttpStatusCode.BadRequest, admin.send("/admin/settings", mapOf("key" to "nothing", "value" to "1")).status)
    }

    @Test
    fun unknownIdsAndMethodsAreRefused() = adminTest {
        admin.get("/admin")
        for (path in listOf("/admin/users/01933b6e-0000-7000-8000-000000000009/role", "/admin/backups/nope/restore", "/admin/backups/nope/download", "/admin/signups/01933b6e-0000-7000-8000-000000000009/approve")) {
            assertEquals(HttpStatusCode.NotFound, admin.send(path, mapOf("key" to "role", "value" to "true")).status, path)
            admin.get("/admin")
        }
    }

    /** docs/scheduler.md §4.3: Server › Scheduled jobs, counts only; Run now refuses jobs that aren't system jobs. */
    @Test
    fun scheduledJobsShowsCountsAndSystemJobs() = adminTest {
        assertEquals(HttpStatusCode.OK, admin.get(Area.Jobs.path).status)
        val page = admin.lastBody
        for (expected in listOf("Scheduled jobs", "Pending reminders", "Due in the next hour", "Failed", "Runner")) assertTrue(expected in page, expected)
        assertEquals(HttpStatusCode.NotFound, admin.send(AdminJobs.RUN_NOW_PATH, mapOf("job" to "reminder:unknown")).status)
    }
}
