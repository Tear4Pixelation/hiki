package io.hiki.app.export

/**
 * The web's [FileSaver]: a download. The bytes go into a `Blob`, a temporary `<a download>` is clicked and removed;
 * where the file lands (or whether the browser asks) is the browser's choice. Returns true once handed over.
 */
object WebFileSaver : FileSaver {
    override suspend fun save(name: String, mimeType: String, bytes: ByteArray): Boolean {
        return try {
            val array = newBytes(bytes.size)
            // Four bytes per call (a little-endian Int32 view over the same buffer), the rest one by one.
            val words = bytes.size / 4
            val view = int32View(array, words)
            for (word in 0 until words) {
                val offset = word * 4
                val value = (bytes[offset].toInt() and 0xFF) or
                    ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[offset + 3].toInt() and 0xFF) shl 24)
                setInt(view, word, value)
            }
            for (index in words * 4 until bytes.size) setByte(array, index, bytes[index].toInt() and 0xFF)
            download(array, name, mimeType)
            true
        } catch (failure: Throwable) {
            println("Hiki: download failed: $failure")
            false
        }
    }
}

private fun newBytes(length: Int): JsAny = js("new Uint8Array(length)")

private fun int32View(array: JsAny, words: Int): JsAny = js("new Int32Array(array.buffer, 0, words)")

private fun setInt(view: JsAny, index: Int, value: Int): Unit = js("(() => { view[index] = value; })()")

private fun setByte(array: JsAny, index: Int, value: Int): Unit = js("(() => { array[index] = value; })()")

private fun download(bytes: JsAny, name: String, mimeType: String): Unit = js(
    """(() => {
        const url = URL.createObjectURL(new Blob([bytes], { type: mimeType }));
        const link = document.createElement('a');
        link.href = url;
        link.download = name;
        link.style.display = 'none';
        document.body.appendChild(link);
        link.click();
        link.remove();
        setTimeout(() => URL.revokeObjectURL(url), 60000);
    })()""",
)
