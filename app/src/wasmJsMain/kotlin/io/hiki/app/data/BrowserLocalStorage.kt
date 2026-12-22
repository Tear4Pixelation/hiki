@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.data

// localStorage can throw (blocked site data, private windows, quota): every access is wrapped in try/catch
// on the JavaScript side, and failures read as "no value" or drop the write.
private fun localStorageRead(key: String): String? =
    js("(() => { try { return window.localStorage.getItem(key); } catch (e) { return null; } })()")

private fun localStorageWrite(key: String, value: String?): Unit = js(
    """(() => { try {
        if (value === null) window.localStorage.removeItem(key); else window.localStorage.setItem(key, value);
    } catch (e) { } })()""",
)

/** Web [KeyValueStorage]: `localStorage`, keys prefixed with `hiki.`. Per browser profile and origin. */
class BrowserLocalStorage : KeyValueStorage {
    override fun read(key: String): String? = localStorageRead(PREFIX + key)

    override fun write(key: String, value: String?) = localStorageWrite(PREFIX + key, value)

    private companion object {
        const val PREFIX = "hiki."
    }
}
