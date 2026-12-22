package io.hiki.app.inbox

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class InboxPeopleDirectoryTest {
    private val ontic = listOf(
        DirectoryMember("u-jan", "Jan Berger", "jan"),
        DirectoryMember("u-noah", "Noah Fischer", "noah.f"),
        DirectoryMember("u-anna", "Anna Novak", "anna.n"),
    )
    private val garden = listOf(DirectoryMember("u-lena", "Lena Fischer", "lena"), DirectoryMember("u-anna", "Anna Novak", "anna.n"))

    @Test
    fun membersOfEveryWorkspaceWithoutTheUserAndWithoutRepeats() = runTest {
        var calls = 0
        var now = 0L
        val directory = InboxPeopleDirectory(
            workspaceIds = { listOf("w-ontic", "w-garden", "w-offline") },
            members = { workspaceId ->
                calls++
                when (workspaceId) {
                    "w-ontic" -> ontic
                    "w-garden" -> garden
                    else -> null
                }
            },
            selfUserId = { "u-jan" },
            nowMillis = { now },
        )
        assertEquals(listOf("Anna Novak", "Lena Fischer", "Noah Fischer"), directory.people("").map { it.name })
        assertEquals(listOf("u-lena", "u-noah"), directory.people("fisch").map { it.userId }, "any part of the name")
        assertEquals(listOf("u-noah"), directory.people("noah.").map { it.userId }, "or the username")
        assertEquals(listOf("u-anna"), directory.people("ÁN").map { it.userId }, "case and accents ignored")
        assertEquals(3, calls, "loaded once while cached")
        now += 10 * 60_000L
        directory.people("a")
        assertEquals(6, calls, "reloaded after the cache time")
    }
}
