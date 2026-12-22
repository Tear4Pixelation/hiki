package io.hiki.server.notifications

import io.hiki.core.access.UserId
import io.hiki.core.notifications.NotificationKind
import io.hiki.server.SchemaFixtureTest
import io.hiki.server.accounts.AccountsDatabase
import io.hiki.server.accounts.AccountsSchema
import io.hiki.server.accounts.TestClock
import kotlinx.coroutines.runBlocking
import java.io.File
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * accounts.db 10 → 11 (notifications-api.md §7) on a real schema-10 file (the released fixture) holding notifications
 * written by the old notifier: the rows keep their kind, payload and read state, get `legacy:<id>` keys, and read back
 * through the new inbox; a second notifier write with the same key upserts.
 */
class InboxMigrationTest {
    @Test
    fun schemaTenNotificationsSurviveTheMigration() = runBlocking {
        val fixture = SchemaFixtureTest.fixtureDirectories().single { it.name == "server18-accounts10" }
        val dataDirectory = SchemaFixtureTest.loadFixture(fixture)
        val accountsFile = File(dataDirectory, "accounts.db")
        assertEquals(10, SchemaFixtureTest.schemaVersion(accountsFile))
        val userId = DriverManager.getConnection("jdbc:sqlite:${accountsFile.path}").use { connection ->
            val user = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT id FROM users WHERE kind = 'person' LIMIT 1").use { result -> result.next(); result.getString(1) }
            }
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """INSERT INTO notifications(id, user_id, kind, payload_json, created_at, read_at) VALUES
                      ('n-signin', '$user', 'NewSignIn', '{"sessionId":"s-old"}', 1000, NULL),
                      ('n-reset', '$user', 'ResetLinkCreated', '{}', 2000, 2500),
                      ('n-gone', '$user', 'MentionedLater', '{}', 3000, NULL)""",
                )
            }
            user
        }
        val database = AccountsDatabase.open(dataDirectory.path)
        try {
            assertEquals(AccountsSchema.VERSION, SchemaFixtureTest.schemaVersion(accountsFile))
            for (table in listOf("page_follows", "thread_mutes", "notification_tombstones", "inbox_versions")) {
                assertTrue(SchemaFixtureTest.tableExists(accountsFile, table), table)
            }
            val keys = database.transaction { query("SELECT id, source_key, version FROM notifications ORDER BY id") { Triple(it.text(0), it.text(1), it.long(2)) } }
            assertEquals(listOf(Triple("n-gone", "legacy:n-gone", 0L), Triple("n-reset", "legacy:n-reset", 0L), Triple("n-signin", "legacy:n-signin", 0L)), keys)

            val hooks = InboxHooks()
            val clock = TestClock()
            val inbox = InboxService(database, clock, hooks)
            val delta = inbox.delta(UserId(userId), 0, null)
            // A removed kind is skipped; the others read as account events, newest first.
            assertEquals(listOf("n-reset", "n-signin"), delta.items.map { it.id })
            val signIn = delta.items.single { it.id == "n-signin" }
            assertEquals(NotificationKind.NewSignIn.name, signIn.kind)
            assertEquals("s-old", signIn.target?.sessionId)
            assertNull(signIn.readAt)
            assertEquals(2500L, delta.items.single { it.id == "n-reset" }.readAt)
            assertEquals(1, delta.unread)

            // The new notifier writes next to the old rows; the unique key holds (an upsert, not a second row).
            val notifier = InAppNotifier(database, clock, hooks, SubscriptionStore(database, clock))
            repeat(2) { notifier.notify(UserId(userId), accountEvent(NotificationKind.NewSignIn, "signin:s-new", 4000, sessionId = "s-new")) }
            assertEquals(3, inbox.delta(UserId(userId), 0, null).items.size)
        } finally {
            database.close()
        }
    }
}
