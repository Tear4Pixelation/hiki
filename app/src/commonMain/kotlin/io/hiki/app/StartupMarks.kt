package io.hiki.app

/**
 * Named moments of a start and of a workspace opening (docs/web-load-perf.md), for measuring. The web app sets [sink]
 * to `performance.mark("hiki:<name>")` (plus a console line with `?debugTiming`); elsewhere nothing listens and a mark
 * costs one null check.
 */
object StartupMarks {
    var sink: ((String) -> Unit)? = null

    fun mark(name: String) {
        sink?.invoke(name)
    }
}
