package io.hiki.core.query

import kotlin.test.Test

/** D4.4 on the JVM (`HIKI_MEASURE=1`): [QueryScaleMeasurement] with a sampler showing the hottest Hiki frames. */
class QueryScaleMeasurementJvm {
    @Test
    fun tenThousandItems() {
        if (System.getenv("HIKI_MEASURE") != "1") return
        QueryScaleMeasurement.run(::sampled)
    }

    /** Samples the calling thread every millisecond while [body] runs and prints the hottest Hiki frames. */
    private fun sampled(label: String, body: () -> Unit) {
        val target = Thread.currentThread()
        val counts = HashMap<String, Int>()
        var samples = 0
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread {
            while (running.get()) {
                val stack = target.stackTrace
                samples++
                stack.firstOrNull { it.className.startsWith("io.hiki") }?.let { frame ->
                    val key = "${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}"
                    counts[key] = (counts[key] ?: 0) + 1
                }
                Thread.sleep(1)
            }
        }
        sampler.start()
        try {
            body()
        } finally {
            running.set(false)
            sampler.join()
            println("MEASURE sampled $label ($samples samples), top frames:")
            counts.entries.sortedByDescending { it.value }.take(20).forEach { println("MEASURE   ${it.value} ${it.key}") }
        }
    }
}
