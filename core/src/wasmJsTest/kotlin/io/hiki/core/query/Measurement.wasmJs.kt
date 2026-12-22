package io.hiki.core.query

import kotlin.test.Test

private fun measureFlag(): Boolean = js("typeof process !== 'undefined' && process.env.HIKI_MEASURE === '1'")

/** D4.4 on wasm under Node (`HIKI_MEASURE=1`): [QueryScaleMeasurement]. */
class QueryScaleMeasurementWasm {
    @Test
    fun tenThousandItems() {
        if (!measureFlag()) return
        QueryScaleMeasurement.run { _, body -> body() }
    }
}
