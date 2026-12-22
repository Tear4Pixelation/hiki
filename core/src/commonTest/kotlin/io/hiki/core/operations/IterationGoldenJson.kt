package io.hiki.core.operations

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import io.hiki.core.model.PageId
import io.hiki.core.operations.OperationFixtures.Companion.uuid

/**
 * Golden JSON of the iteration kinds (docs/iterations.md, OPS_VERSION 27). These strings are the wire format: a failing
 * test means the format changed, which must never happen for a released kind.
 */
object IterationGoldenJson {
    private val pageId = PageId(uuid(1))
    private val iterationId = IterationId(uuid(40))
    private val ana = CommentAuthorRef.Person("ana")

    val golden: Map<String, Pair<Change, String>> = mapOf(
        "page.saveIteration" to (
            Change.PageSaveIteration(pageId, iterationId, "v2.0", ana, IterationKind.Published, body = "Notes") to
                """{"kind":"page.saveIteration","pageId":"${uuid(1)}","iterationId":"${uuid(40)}","message":"v2.0",""" +
                """"author":{"type":"user","userId":"ana"},"iterationKind":"published","body":"Notes"}"""
            ),
        "iteration.edit" to (
            Change.IterationEdit(iterationId, "Better", ana) to
                """{"kind":"iteration.edit","iterationId":"${uuid(40)}","message":"Better","by":{"type":"user","userId":"ana"}}"""
            ),
        "iteration.delete" to (
            Change.IterationDelete(iterationId, ana) to
                """{"kind":"iteration.delete","iterationId":"${uuid(40)}","deletedBy":{"type":"user","userId":"ana"}}"""
            ),
        "iteration.keep" to (
            Change.IterationKeep(iterationId, true) to """{"kind":"iteration.keep","iterationId":"${uuid(40)}","keep":true}"""
            ),
        "iteration.setPublished" to (
            Change.IterationSetPublished(iterationId, false) to
                """{"kind":"iteration.setPublished","iterationId":"${uuid(40)}","published":false}"""
            ),
    )
}
