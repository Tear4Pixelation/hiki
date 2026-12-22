package io.hiki.core.find

/**
 * The replacement text for one match (docs/ui-find-replace.md §5.4). Literal mode inserts [template] as typed. Regex
 * mode is expanded here, not by `Regex.replace` (its `\$` escape differs from what users know from VS Code and JS):
 *
 * - `$0`, `$&`: the whole match; `$1` … `$99`: group n (empty if it didn't take part; `$12` is group 12 if it exists,
 *   else group 1 then "2"; a group the pattern doesn't have stays as written); `${name}`: a named group; `$$`: `$`.
 * - `\n`, `\t`, `\\`: line break, tab, backslash; any other `\x` stays as written. Whether a line break is kept is the
 *   writer's rule ([MarkdownReplacement]).
 */
object ReplacementExpander {
    fun expand(template: String, match: FindMatch, regex: Boolean): String {
        if (!regex) return template
        val groups = match.groups
        val result = StringBuilder()
        var index = 0
        while (index < template.length) {
            val character = template[index]
            val next = template.getOrNull(index + 1)
            when {
                character == '\\' && next != null -> {
                    when (next) {
                        'n' -> result.append('\n')
                        't' -> result.append('\t')
                        '\\' -> result.append('\\')
                        else -> result.append(character).append(next)
                    }
                    index += 2
                }
                character == '$' && next == '$' -> {
                    result.append('$')
                    index += 2
                }
                character == '$' && next == '&' -> {
                    result.append(match.value)
                    index += 2
                }
                character == '$' && next == '{' -> {
                    val close = template.indexOf('}', index + 2)
                    val name = if (close > 0) template.substring(index + 2, close) else null
                    if (name != null && name in match.namedGroups) {
                        result.append(match.namedGroups[name].orEmpty())
                        index = close + 1
                    } else if (name != null && name.isNotEmpty() && name.all { it.isDigit() } && name.toInt() < groups.size) {
                        result.append(groups[name.toInt()].orEmpty())
                        index = close + 1
                    } else {
                        result.append(character)
                        index++
                    }
                }
                character == '$' && next != null && next.isDigit() -> {
                    val first = next.digitToInt()
                    val second = template.getOrNull(index + 2)?.takeIf { it.isDigit() }?.digitToInt()
                    val twoDigits = second?.let { first * 10 + it }
                    when {
                        twoDigits != null && twoDigits < groups.size -> {
                            result.append(groups[twoDigits].orEmpty())
                            index += 3
                        }
                        first < groups.size -> {
                            result.append(groups[first].orEmpty())
                            index += 2
                        }
                        else -> {
                            result.append(character)
                            index++
                        }
                    }
                }
                else -> {
                    result.append(character)
                    index++
                }
            }
        }
        return result.toString()
    }
}
