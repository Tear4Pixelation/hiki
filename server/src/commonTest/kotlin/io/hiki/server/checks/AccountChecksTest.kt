package io.hiki.server.checks

import io.hiki.core.checks.CheckActionRequest
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckNames
import io.hiki.core.notifications.NotificationKind
import io.hiki.server.accounts.accountsTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

/** S3's account checks (docs/scheduler.md §4.2 C4, C5): guests about to be removed and agent keys expiring. */
class AccountChecksTest {
    @Test
    fun aGuestAboutToBeRemovedTellsTheInviterWhoCanExtend() = accountsTest {
        val (admin, _) = firstAdmin()
        val (jan, _) = member(admin, "jan")
        val (lukas, _) = member(admin, "lukas")
        val removeAfter = (clock.now() + 5.days).toEpochMilliseconds()
        accounts.database.transaction {
            execute("UPDATE users SET account_type = 'guest', remove_after = ?, invited_by = ? WHERE id = ?", removeAfter, jan.id.value, lukas.id.value)
        }
        accounts.guests.reload()
        assertEquals(1, accounts.checks.run(CheckNames.GUESTS_REMOVAL))
        val item = accounts.inbox.delta(jan.id, 0, null).items.single { it.kind == NotificationKind.GuestCheck.name }
        assertEquals("Lukas", item.check?.subjectName)
        assertEquals(removeAfter, item.check?.expiresAt)
        // Someone else can't; the inviter can.
        val (mira, _) = member(admin, "mira")
        assertFalse(accounts.checks.act(mira.id, CheckActionRequest(CheckNames.GUESTS_REMOVAL, lukas.id.value, CheckActions.EXTEND)))
        assertTrue(accounts.checks.act(jan.id, CheckActionRequest(CheckNames.GUESTS_REMOVAL, lukas.id.value, CheckActions.EXTEND)))
        val extended = accounts.database.transaction { queryOne("SELECT remove_after FROM users WHERE id = ?", lukas.id.value) { it.long(0) } }
        assertEquals(removeAfter + 30.days.inWholeMilliseconds, extended)
        assertEquals(0, accounts.checks.run(CheckNames.GUESTS_REMOVAL))
        assertTrue(accounts.inbox.delta(jan.id, 0, null).items.none { it.kind == NotificationKind.GuestCheck.name })
    }

    @Test
    fun anExpiringAgentKeyTellsItsOwnerWhoCanRevokeIt() = accountsTest {
        val (admin, _) = firstAdmin()
        val (jan, _) = member(admin, "jan")
        val now = clock.now().toEpochMilliseconds()
        accounts.database.transaction {
            execute("INSERT INTO agents(id, owner_user_id, name, created_at) VALUES ('a1', ?, 'Research agent', ?)", jan.id.value, now)
            execute("INSERT INTO agent_keys(id, agent_id, name, secret_hash, created_at, expires_at) VALUES ('k1', 'a1', 'Laptop', 'h1', ?, ?)", now, now + 10.days.inWholeMilliseconds)
            execute("INSERT INTO agent_keys(id, agent_id, name, secret_hash, created_at, expires_at) VALUES ('k2', 'a1', 'Server', 'h2', ?, ?)", now, now + 60.days.inWholeMilliseconds)
        }
        assertEquals(1, accounts.checks.run(CheckNames.AGENT_KEYS), "only the key within 14 days")
        val item = accounts.inbox.delta(jan.id, 0, null).items.single { it.kind == NotificationKind.AgentKeyCheck.name }
        assertEquals("Research agent", item.check?.subjectName)
        assertTrue(accounts.checks.act(jan.id, CheckActionRequest(CheckNames.AGENT_KEYS, "a1/k1", CheckActions.REVOKE)))
        assertNotNull(accounts.database.transaction { queryOne("SELECT revoked_at FROM agent_keys WHERE id = 'k1'") { if (it.isNull(0)) null else it.long(0) } })
        assertEquals(0, accounts.checks.run(CheckNames.AGENT_KEYS))
    }
}
