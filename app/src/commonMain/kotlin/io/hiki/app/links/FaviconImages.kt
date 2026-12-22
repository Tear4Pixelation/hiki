package io.hiki.app.links

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.decodeToImageBitmap

/**
 * Decoded favicons for the editor's web links (docs/links.md §3.5): asks [source] once per host and keeps the decoded
 * image (or nothing: the globe). [imageFor] is snapshot state, so links redraw when an icon arrives.
 */
class FaviconImages(private val source: FaviconSource, private val scope: CoroutineScope) {
    private val images = mutableStateMapOf<String, ImageBitmap?>()
    private val asked = HashSet<String>()

    /** The icon of [url]'s host, or null (not loaded yet, none, or undecodable: the globe). */
    fun imageFor(url: String): ImageBitmap? {
        val host = FaviconHosts.hostOf(url) ?: return null
        if (asked.add(host)) {
            scope.launch {
                val result = runCatching { source.favicon(host) }.getOrNull()
                val image = (result as? FaviconResult.Icon)?.let { decodeFavicon(it.bytes) }
                images[host] = image
                // Unavailable (offline, rate-limited): ask again the next time a link needs it.
                if (result !is FaviconResult.Icon && result != FaviconResult.None) asked.remove(host)
            }
        }
        return images[host]
    }
}

/** The editor's favicons; null (globes only) in previews, tests and where there is no session. */
val LocalFaviconImages = staticCompositionLocalOf<FaviconImages?> { null }

/**
 * Decodes favicon bytes with the platform's image stack (Skia on desktop and web, Android's decoders): an ICO is first
 * cut down to its best frame ([FaviconFrames.bestIcoFrame]). Null when it can't be decoded (the globe).
 */
fun decodeFavicon(bytes: ByteArray): ImageBitmap? = runCatching {
    (FaviconFrames.bestIcoFrame(bytes) ?: bytes).decodeToImageBitmap()
}.getOrNull()

/** ICO frame choice (pure, tested). */
object FaviconFrames {
    /** The size the editor draws favicons at, in pixels on a 2× screen: frames closest to it (but not smaller) win. */
    const val PREFERRED_SIZE = 32

    /**
     * For an ICO ([bytes] starting `00 00 01 00`) with several images: a one-image ICO of the best frame (the smallest
     * one at least [PREFERRED_SIZE] wide, else the largest; deeper colour breaks ties). Null for other formats, a
     * single-image ICO or a malformed one (decoded as it is).
     */
    fun bestIcoFrame(bytes: ByteArray): ByteArray? {
        if (bytes.size < 6 || bytes[0].toInt() != 0 || bytes[1].toInt() != 0 || bytes[2].toInt() != 1 || bytes[3].toInt() != 0) return null
        val count = u16(bytes, 4)
        if (count < 2 || bytes.size < 6 + count * 16) return null
        class Frame(val entry: Int, val size: Int, val bitCount: Int, val length: Int, val offset: Int)
        val frames = (0 until count).map { index ->
            val entry = 6 + index * 16
            val width = (bytes[entry].toInt() and 0xFF).let { if (it == 0) 256 else it }
            Frame(entry, width, u16(bytes, entry + 6), u32(bytes, entry + 8), u32(bytes, entry + 12))
        }.filter { frame -> frame.length > 0 && frame.offset >= 0 && frame.offset.toLong() + frame.length <= bytes.size }
        if (frames.isEmpty()) return null
        val large = frames.filter { it.size >= PREFERRED_SIZE }
        val best = if (large.isNotEmpty()) {
            large.sortedWith(compareBy<Frame> { it.size }.thenByDescending { it.bitCount }).first()
        } else {
            frames.sortedWith(compareByDescending<Frame> { it.size }.thenByDescending { it.bitCount }).first()
        }
        val header = ByteArray(22)
        header[2] = 1
        header[4] = 1
        bytes.copyInto(header, 6, best.entry, best.entry + 12)
        putU32(header, 18, 22)
        return header + bytes.copyOfRange(best.offset, best.offset + best.length)
    }

    private fun u16(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, at: Int): Int = u16(bytes, at) or (u16(bytes, at + 2) shl 16)

    private fun putU32(bytes: ByteArray, at: Int, value: Int) {
        for (i in 0 until 4) bytes[at + i] = (value shr (8 * i)).toByte()
    }
}
