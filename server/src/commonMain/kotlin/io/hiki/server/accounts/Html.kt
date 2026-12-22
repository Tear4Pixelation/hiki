package io.hiki.server.accounts

/**
 * Markup that is safe to put into a page: made by [html] (which escapes every text and attribute value), or by our own
 * generators ([QrCode.toSvg], [icon]). There is no way to turn an arbitrary [String] into [Html] except [Html.trusted],
 * which only this package's constant markup uses.
 */
class Html private constructor(val markup: String) {
    override fun toString(): String = markup

    companion object {
        val EMPTY = Html("")

        /** Markup we wrote ourselves (constants, generated SVG). Never pass user input. */
        internal fun trusted(markup: String): Html = Html(markup)
    }
}

/**
 * The page templating layer of the served identity pages: a small builder in which **everything is escaped by
 * default**. Text goes through [text]; attribute values are always escaped; only [Html] values (built here or by our
 * own generators) are inserted as markup.
 *
 * ```
 * val fragment = html {
 *     element("p", "class" to "lede") {
 *         text("Invited by ")
 *         element("b") { text(inviter.displayName) }   // "<b>Mallory &lt;script&gt;</b>"
 *     }
 * }
 * ```
 *
 * Attributes: a `null` or `false` value leaves the attribute out, `true` writes it bare (`required`), anything else is
 * written as its escaped string.
 */
class HtmlBuilder {
    private val output = StringBuilder()

    /** Escaped text. */
    fun text(value: String) {
        appendEscaped(output, value)
    }

    /** Markup built elsewhere (escaped there). */
    fun append(fragment: Html) {
        output.append(fragment.markup)
    }

    /** `<tag attributes>body</tag>`. */
    fun element(tag: String, vararg attributes: Pair<String, Any?>, body: HtmlBuilder.() -> Unit = {}) {
        openTag(tag, attributes)
        body()
        output.append("</").append(tag).append('>')
    }

    /** A void element (`<input …>`, `<meta …>`): no body, no end tag. */
    fun void(tag: String, vararg attributes: Pair<String, Any?>) {
        openTag(tag, attributes)
    }

    private fun openTag(tag: String, attributes: Array<out Pair<String, Any?>>) {
        require(tag.all { it.isLetterOrDigit() }) { "bad tag $tag" }
        output.append('<').append(tag)
        for ((name, value) in attributes) {
            require(name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "bad attribute $name" }
            when (value) {
                null, false -> Unit
                true -> output.append(' ').append(name)
                else -> {
                    output.append(' ').append(name).append("=\"")
                    appendEscaped(output, value.toString())
                    output.append('"')
                }
            }
        }
        output.append('>')
    }

    fun build(): Html = Html.trusted(output.toString())

    internal companion object {
        fun appendEscaped(target: StringBuilder, value: String) {
            for (character in value) {
                when (character) {
                    '&' -> target.append("&amp;")
                    '<' -> target.append("&lt;")
                    '>' -> target.append("&gt;")
                    '"' -> target.append("&quot;")
                    '\'' -> target.append("&#39;")
                    else -> target.append(character)
                }
            }
        }
    }
}

/** Builds a fragment; see [HtmlBuilder]. */
fun html(body: HtmlBuilder.() -> Unit): Html = HtmlBuilder().apply(body).build()

/** Class attribute value from the non-blank parts, or null (no attribute). */
internal fun classes(vararg parts: String?): String? = parts.filterNot { it.isNullOrBlank() }.joinToString(" ").ifEmpty { null }
