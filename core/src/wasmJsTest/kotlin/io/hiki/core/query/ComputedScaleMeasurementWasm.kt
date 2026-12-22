package io.hiki.core.query

import kotlin.test.Test

private fun computedMeasureFlag(): Boolean = js("typeof process !== 'undefined' && process.env.HIKI_MEASURE === '1'")

/** D5's computed columns at scale on wasm under Node (`HIKI_MEASURE=1`): [ComputedScaleMeasurement]. */
class ComputedScaleMeasurementWasm {
    @Test
    fun computedColumns() {
        if (!computedMeasureFlag()) return
        ComputedScaleMeasurement.run()
    }
}
