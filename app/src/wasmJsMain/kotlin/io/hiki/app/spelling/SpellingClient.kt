@file:JsModule("hiki-spelling-worker/client.js")
@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.spelling

import kotlin.js.Promise

/** app/web-spelling/client.js: the languages, their states and the workers. */
internal external class SpellingClient(onChange: () -> Unit) : JsAny {
    fun download(code: String): Promise<JsBoolean>
    fun update(code: String): Promise<JsBoolean>
    fun cancel(code: String): Promise<JsAny?>
    fun remove(code: String): Promise<JsAny?>
    fun downloadBytes(codes: JsArray<JsString>): Double
    fun check(text: String, code: String): Promise<JsString>
    fun detect(text: String, candidates: JsArray<JsString>): Promise<JsString?>
    fun release()
}
