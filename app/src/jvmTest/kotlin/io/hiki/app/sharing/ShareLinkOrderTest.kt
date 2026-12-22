package io.hiki.app.sharing

import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.LinkTargetRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The user's decision of 2026-11-17: expired and switched-off links show with their status, below every working link. */
class ShareLinkOrderTest {
    private fun link(id: String, status: String, inherited: Boolean = false) = LinkSummary(
        linkId = id, workspaceId = "w", target = LinkTargetRef("page", "p"), audience = "anyone", level = "view",
        hasPassword = false, createdAt = 0, status = status, inherited = inherited,
    )

    @Test
    fun workingLinksComeFirstThenExpiredAndSwitchedOffAndRevokedNever() {
        val links = listOf(
            link("expired", LinkStatuses.EXPIRED),
            link("own", LinkStatuses.ACTIVE),
            link("revoked", LinkStatuses.REVOKED),
            link("off", LinkStatuses.OFF),
            link("inherited", LinkStatuses.ACTIVE, inherited = true),
        )
        assertEquals(listOf("own", "inherited", "expired", "off"), orderedLinks(links).map { it.linkId })
    }

    @Test
    fun onlyLinksThatDontWorkCarryAStatusTag() {
        assertEquals("Expired", linkStatusTag(LinkStatuses.EXPIRED))
        assertEquals("Switched off", linkStatusTag(LinkStatuses.OFF))
        assertNull(linkStatusTag(LinkStatuses.ACTIVE))
    }
}
