package io.hiki.server.favicons

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.time.Duration

/** A [FaviconTransport] with fixed DNS answers and responses by URL; records every request. */
internal class FakeFaviconTransport(
    private val addresses: Map<String, List<String>> = emptyMap(),
    private val responses: Map<String, FaviconHttpResponse> = emptyMap(),
) {
    val resolved = ArrayList<String>()
    val requests = ArrayList<Pair<String, String>>()

    val transport = object : FaviconTransport {
        override suspend fun resolve(host: String): List<String> {
            resolved += host
            return addresses[host].orEmpty()
        }

        override suspend fun get(url: String, address: String, maxBytes: Int, timeout: Duration): FaviconHttpResponse? {
            requests += url to address
            val response = responses[url] ?: return FaviconHttpResponse(404, "text/html", null, ByteArray(0))
            if (response.body.size > maxBytes) return FaviconHttpResponse(response.status, response.contentType, response.location, response.body.copyOf(maxBytes), truncated = true)
            return response
        }
    }

    val requestedUrls: List<String> get() = requests.map { it.first }
}

internal fun ok(body: ByteArray, type: String? = "image/png") = FaviconHttpResponse(200, type, null, body)

internal fun redirect(location: String, status: Int = 302) = FaviconHttpResponse(status, null, location, ByteArray(0))

internal fun html(text: String) = FaviconHttpResponse(200, "text/html; charset=utf-8", null, text.encodeToByteArray())

/** A PNG written by the JDK (an encoder independent of ours), of [image]. */
internal fun jdkPng(image: BufferedImage): ByteArray =
    ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()

/** A [width] × [height] ARGB image: opaque red left half, half-transparent blue right half. */
internal fun twoColourImage(width: Int, height: Int): BufferedImage {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, if (x < width / 2) 0xFFFF0000.toInt() else 0x800000FF.toInt())
    return image
}

/** An ICO container around [entries] (width, height, PNG or BMP data). */
internal fun icoOf(entries: List<Triple<Int, Int, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    fun le(value: Int, bytes: Int) { for (i in 0 until bytes) out.write((value ushr (8 * i)) and 0xFF) }
    le(0, 2); le(1, 2); le(entries.size, 2)
    var offset = 6 + 16 * entries.size
    for ((width, height, data) in entries) {
        out.write(width and 0xFF); out.write(height and 0xFF); out.write(0); out.write(0)
        le(1, 2); le(32, 2); le(data.size, 4); le(offset, 4)
        offset += data.size
    }
    for ((_, _, data) in entries) out.write(data)
    return out.toByteArray()
}
