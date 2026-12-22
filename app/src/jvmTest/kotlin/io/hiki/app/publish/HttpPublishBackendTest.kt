package io.hiki.app.publish

import kotlin.test.Test
import kotlin.test.assertEquals

/** The client's own rules (docs/publish.md §1 "Version label"): the next number after the last label. */
class HttpPublishBackendTest {
    @Test
    fun theNextLabelCountsOn() {
        assertEquals("v1.0", HttpPublishBackend.nextLabel(null))
        assertEquals("v2.4", HttpPublishBackend.nextLabel("v2.3"))
        assertEquals("Beta 4", HttpPublishBackend.nextLabel("Beta 3"))
        assertEquals("2026.10", HttpPublishBackend.nextLabel("2026.09"))
        assertEquals("v1.0-rc2", HttpPublishBackend.nextLabel("v1.0-rc1"))
        assertEquals("first-2", HttpPublishBackend.nextLabel("first"))
        assertEquals(PublishScope.Workspace, HttpPublishBackend.scopeOf(HttpPublishBackend.scopeName(PublishScope.Workspace)))
    }
}
