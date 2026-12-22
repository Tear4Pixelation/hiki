package io.hiki.app.iterations

import io.hiki.core.iterations.ChangeCounts
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals

/** The list's words: sizes in the move's storage format, the Published title and pill. */
class IterationTextsTest {
    @Test
    fun sizesUseTheMovesStorageFormat() {
        assertEquals("512 bytes", IterationTexts.size(512))
        assertEquals("1 KB", IterationTexts.size(1024))
        assertEquals("82.1 KB", IterationTexts.size(84_000))
        assertEquals("1.2 MB", IterationTexts.size(1_200_000))
    }

    @Test
    fun aPublishedIterationReadsPublishedWithItsBadge() {
        val entry = IterationEntry(
            id = IterationId("i"), pageId = PageId("p"), message = "v2.3", kind = IterationKind.Published,
            author = IterationAuthor("jan", "Jan"), createdAt = 0, counts = ChangeCounts(0, 0, 0), byteSize = 0,
            availableOffline = true, canEditMessage = true, canDelete = false,
        )
        assertEquals("Published v2.3", IterationTexts.title(entry))
        assertEquals("Published", IterationTexts.pillOf(entry))
        assertEquals("Before restoring", IterationTexts.pillOf(entry.copy(kind = IterationKind.BeforeRestore)))
    }

    @Test
    fun aDeletedPublishedVersionReadsUnpublishedAndExpiresLikeAnAutomaticOne() {
        val entry = IterationEntry(
            id = IterationId("i"), pageId = PageId("p"), message = "v2.0", kind = IterationKind.Published,
            author = IterationAuthor("jan", "Jan"), createdAt = 0, counts = ChangeCounts(0, 0, 0), byteSize = 0,
            availableOffline = true, canEditMessage = true, canDelete = true, unpublished = true,
        )
        assertEquals(true, IterationTexts.isUnpublished(entry))
        assertEquals(false, IterationTexts.isPublished(entry))
        assertEquals("v2.0", IterationTexts.title(entry))
        assertEquals("Unpublished", IterationTexts.pillOf(entry))
        assertEquals(true, IterationTexts.expires(entry))
        // Restored: Published again.
        val restored = entry.copy(unpublished = false)
        assertEquals("Published v2.0", IterationTexts.title(restored))
        assertEquals(false, IterationTexts.expires(restored))
    }
}
