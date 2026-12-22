package io.hiki.core.query

import kotlin.test.Test

/** D5's computed columns at scale on the JVM (`HIKI_MEASURE=1`): [ComputedScaleMeasurement]. */
class ComputedScaleMeasurementJvm {
    @Test
    fun computedColumns() {
        if (System.getenv("HIKI_MEASURE") != "1") return
        ComputedScaleMeasurement.run()
    }
}
