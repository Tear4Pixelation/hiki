package io.hiki.core.sync

/**
 * Capabilities a server reports in `GET /api/v1/health`'s `features` array (docs/embeds.md §7): features whose safety
 * rests on a server check, which the apps enable only against a server that lists them. A server without the field
 * (older than the first feature listed here) supports none of them.
 */
object ServerFeatures {
    /** Embed blocks (docs/embeds.md): the server's footprint needs View on an embed's source page. */
    const val EMBEDS: String = "embeds"

    /** Everything this build's server supports, in the order `/health` lists them. */
    val ALL: List<String> = listOf(EMBEDS)
}
