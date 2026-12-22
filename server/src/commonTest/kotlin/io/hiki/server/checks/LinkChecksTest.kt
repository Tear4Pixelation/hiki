package io.hiki.server.checks

import io.hiki.core.access.LinkId
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkTargetRef
import io.hiki.core.checks.CheckActionRequest
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckNames
import io.hiki.core.model.PageId
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.sync.FeedScope
import io.hiki.server.DeviceGate
import io.hiki.server.accounts.AccountsHarness
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.LinkState
import io.hiki.server.accounts.User
import io.hiki.server.accounts.accountsTest
import io.hiki.server.notifications.InboxPage
import io.hiki.server.notifications.InboxPages
import io.hiki.server.notifications.InboxRecipient
import io.hiki.server.notifications.InboxWorkspacePages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * The link checks (docs/scheduler.md §4.1–§4.3, C1–C3) over a real `accounts.db` with a fake clock: findings, the
 * creator's one upserted Inbox item, Keep (silences for the threshold), Revoke, Set expiry, a use that resolves it, and
 * the opens per ISO week without identity.
 */
class LinkChecksTest {
    private class AllPages : InboxPages {
        override suspend fun resolve(viewer: InboxRecipient, workspaceId: String, pageIds: Set<String>): InboxWorkspacePages {
            val pages = pageIds.associateWith { InboxPage("Q1 launch plan") }
            return InboxWorkspacePages(DeviceGate.forScopes(viewer.principalKey, pages.keys.mapTo(HashSet()) { FeedScope.page(PageId(it)) }), pages)
        }
    }

    private class Setup(val harness: AccountsHarness, val jan: User, val mira: User) {
        val accounts get() = harness.accounts
        val checks get() = accounts.checks

        /** Who may manage links now (the module's LinkService rule in production); everyone until a test says otherwise. */
        val managers = HashSet<String>()

        suspend fun link(audience: String = LinkAudiences.ANYONE, expiresAt: Instant? = null, creator: User = jan): LinkId {
            val (linkId, _) = accounts.links.createPending(WORKSPACE, LinkTargetRef("page", PAGE), audience, null, expiresAt, false, null, creator.id)
            accounts.links.activate(linkId, Actor.Person(creator.id, null))
            accounts.links.reload()
            return linkId
        }

        suspend fun checkItems(user: User) = accounts.inbox.delta(user.id, 0, null).items.filter { it.kind == NotificationKind.LinkCheck.name }
    }

    private fun checksTest(body: suspend Setup.() -> Unit) = accountsTest {
        val (admin, _) = firstAdmin()
        val (jan, _) = member(admin, "jan")
        val (mira, _) = member(admin, "mira")
        accounts.workspaces.registerPersonal(WORKSPACE, "Studio", jan.id)
        accounts.inboxHooks.pages = AllPages()
        val setup = Setup(this, jan, mira)
        setup.managers += listOf(jan.id.value, mira.id.value)
        accounts.checks.mayManageLink = { userId, _ -> userId.value in setup.managers }
        setup.body()
    }

    @Test
    fun anUnusedPublicLinkTellsItsCreatorOnceAndKeepSilencesIt() = checksTest {
        val linkId = link()
        harness.clock.advance(89.days)
        assertEquals(0, checks.run(CheckNames.LINKS_UNUSED))
        harness.clock.advance(2.days)
        assertEquals(1, checks.run(CheckNames.LINKS_UNUSED))
        assertEquals(1, checks.run(CheckNames.LINKS_UNUSED), "the next day: the same finding")
        val item = checkItems(jan).single()
        assertEquals(CheckNames.sourceKey(CheckNames.LINKS_UNUSED, linkId.value), item.sourceKey)
        assertEquals(LinkAudiences.ANYONE, item.check?.audience)
        assertEquals(0, item.check?.opens13Weeks)
        assertTrue(checkItems(mira).isEmpty())
        // Mira may not act on Jan's link.
        assertFalse(checks.act(mira.id, CheckActionRequest(CheckNames.LINKS_UNUSED, linkId.value, CheckActions.REVOKE)))
        // Keep: gone from the Inbox, silent for 90 days, then back.
        assertTrue(checks.act(jan.id, CheckActionRequest(CheckNames.LINKS_UNUSED, linkId.value, CheckActions.KEEP)))
        assertTrue(checkItems(jan).isEmpty())
        assertEquals(0, checks.run(CheckNames.LINKS_UNUSED))
        harness.clock.advance(91.days)
        assertEquals(1, checks.run(CheckNames.LINKS_UNUSED))
        assertEquals(1, checkItems(jan).size)
        // Don't ask again: for good.
        assertTrue(checks.act(jan.id, CheckActionRequest(CheckNames.LINKS_UNUSED, linkId.value, CheckActions.NEVER_ASK)))
        harness.clock.advance(400.days)
        assertEquals(0, checks.run(CheckNames.LINKS_UNUSED))
        assertTrue(checkItems(jan).isEmpty())
    }

    @Test
    fun revokeEndsTheLinkAndTheFinding() = checksTest {
        val linkId = link()
        harness.clock.advance(100.days)
        checks.run(CheckNames.LINKS_UNUSED)
        assertTrue(checks.act(jan.id, CheckActionRequest(CheckNames.LINKS_UNUSED, linkId.value, CheckActions.REVOKE)))
        assertEquals(LinkState.Revoked, accounts.links.current().link(linkId)?.state)
        assertTrue(checks.findings(CheckNames.LINKS_UNUSED).isEmpty())
        assertTrue(checkItems(jan).isEmpty())
    }

    @Test
    fun aCreatorWhoMayNoLongerManageTheLinkCannotActOnItsFinding() = checksTest {
        // Security fix 2026-12-05: Jan lost Full on the page (or the workspace): Revoke, Extend, Keep and Don't ask
        // again from his Inbox are refused like someone else's finding, and the link stays as it was.
        val linkId = link()
        harness.clock.advance(100.days)
        assertEquals(1, checks.run(CheckNames.LINKS_UNUSED))
        managers -= jan.id.value
        for (action in listOf(CheckActions.REVOKE, CheckActions.KEEP, CheckActions.NEVER_ASK)) {
            assertFalse(checks.act(jan.id, CheckActionRequest(CheckNames.LINKS_UNUSED, linkId.value, action)), action)
        }
        assertEquals(LinkState.Active, accounts.links.current().link(linkId)?.state)
        assertEquals(1, checks.findings(CheckNames.LINKS_UNUSED).size)
        // Not wired at all: refused too (fail closed).
        managers += jan.id.value
        accounts.checks.mayManageLink = null
        assertFalse(checks.act(jan.id, CheckActionRequest(CheckNames.LINKS_UNUSED, linkId.value, CheckActions.REVOKE)))
        assertEquals(LinkState.Active, accounts.links.current().link(linkId)?.state)
    }

    @Test
    fun aLinkUsedAgainResolvesItsFinding() = checksTest {
        val linkId = link()
        harness.clock.advance(100.days)
        checks.run(CheckNames.LINKS_UNUSED)
        assertEquals(1, checkItems(jan).size)
        accounts.links.recordUse(linkId)
        accounts.linkUsage.recordOpen(linkId.value, null)
        assertEquals(0, checks.run(CheckNames.LINKS_UNUSED))
        assertTrue(checkItems(jan).isEmpty(), "retracted")
        // A signed-in link (setting off) and a members-only link are never "public".
        link(audience = LinkAudiences.SIGNED_IN)
        harness.clock.advance(100.days)
        assertEquals(1, checks.run(CheckNames.LINKS_UNUSED), "only the first link, unused again")
    }

    @Test
    fun aLinkWithoutExpiryGetsSetExpiry() = checksTest {
        val linkId = link()
        accounts.links.recordUse(linkId)
        harness.clock.advance(181.days)
        assertEquals(0, checks.run(CheckNames.LINKS_NO_EXPIRY))
        harness.clock.advance(2.days)
        assertEquals(1, checks.run(CheckNames.LINKS_NO_EXPIRY))
        assertTrue(checks.act(jan.id, CheckActionRequest(CheckNames.LINKS_NO_EXPIRY, linkId.value, CheckActions.SET_EXPIRY)))
        val expiresAt = assertNotNull(accounts.links.current().link(linkId)?.expiresAt)
        assertEquals(harness.clock.now() + 30.days, expiresAt)
        assertEquals(0, checks.run(CheckNames.LINKS_NO_EXPIRY))
    }

    @Test
    fun aUsedLinkExpiringSoonCanBeExtended() = checksTest {
        val unusedSoon = link(expiresAt = harness.clock.now() + 5.days)
        val usedSoon = link(expiresAt = harness.clock.now() + 5.days)
        accounts.linkUsage.recordOpen(usedSoon.value, null)
        assertEquals(1, checks.run(CheckNames.LINKS_EXPIRING), "only the one opened in the last 4 weeks")
        assertEquals(usedSoon.value, checks.findings(CheckNames.LINKS_EXPIRING).single().subjectId)
        assertTrue(checks.act(jan.id, CheckActionRequest(CheckNames.LINKS_EXPIRING, usedSoon.value, CheckActions.EXTEND)))
        assertEquals(harness.clock.now() + 35.days, accounts.links.current().link(usedSoon)?.expiresAt)
        assertFalse(checks.findings(CheckNames.LINKS_EXPIRING).any { it.subjectId == unusedSoon.value })
    }

    @Test
    fun opensAreCountedPerWeekWithoutIdentity() = checksTest {
        val linkId = link()
        accounts.linkUsage.recordOpen(linkId.value, null)
        accounts.linkUsage.recordOpen(linkId.value, null)
        // A signed-in person counts once a day.
        accounts.linkUsage.recordOpen(linkId.value, jan.id)
        accounts.linkUsage.recordOpen(linkId.value, jan.id)
        assertEquals(3, accounts.linkUsage.opens(listOf(linkId.value), 13)[linkId.value])
        harness.clock.advance(1.days)
        accounts.linkUsage.recordOpen(linkId.value, jan.id)
        assertEquals(4, accounts.linkUsage.opens(listOf(linkId.value), 13)[linkId.value])
        val columns = accounts.database.transaction { query("PRAGMA table_info(link_usage)") { it.text(1) } }
        assertEquals(listOf("link_id", "week", "opens"), columns, "nothing about who opened it")
        // 13 weeks later the counts are gone.
        harness.clock.advance((14 * 7).days)
        accounts.linkUsage.prune()
        assertEquals(null, accounts.linkUsage.opens(listOf(linkId.value), 13)[linkId.value])
    }

    @Test
    fun isoWeeks() {
        fun day(text: String) = Instant.parse("${text}T12:00:00Z").epochSeconds / 86_400
        assertEquals("2026-W49", LinkUsage.isoWeek(day("2026-12-04")))
        assertEquals("2026-W53", LinkUsage.isoWeek(day("2027-01-01")))
        assertEquals("2025-W01", LinkUsage.isoWeek(day("2024-12-30")))
        assertEquals("2027-W01", LinkUsage.isoWeek(day("2027-01-04")))
    }

    private companion object {
        const val WORKSPACE = "01a2a000-0000-7000-8000-000000000001"
        const val PAGE = "01a2a000-0000-7000-8000-0000000000aa"
    }
}
