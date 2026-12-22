package io.hiki.core.properties

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ValueType

/**
 * A select choice's colour (docs/properties.md §1.11, ui-select.md): a preset name or a custom seed colour `#rrggbb`
 * (lowercase). Presets are names, not colours: the app maps each to a light and a dark tonal pair, so they follow the
 * theme. A custom colour is a seed the app derives the same kind of pair from.
 */
object ChoiceColors {
    /** The palette's presets in their order (the neutral default is "no colour", null). */
    val PRESETS: List<String> = listOf("gray", "brown", "red", "orange", "yellow", "green", "teal", "blue", "purple", "pink")

    private val customPattern = Regex("^#[0-9a-f]{6}$")

    fun isValid(color: String): Boolean = color in PRESETS || customPattern.matches(color)

    fun isCustom(color: String): Boolean = customPattern.matches(color)
}

/**
 * The colour of a new choice next to [existing] (ui-select.md, user decision 2026-11-24): the first preset no choice
 * uses; once all are used, they repeat in order.
 */
fun nextChoiceColor(existing: List<SelectChoice>): String {
    val used = existing.mapNotNull { it.color }.toSet()
    return ChoiceColors.PRESETS.firstOrNull { it !in used } ?: ChoiceColors.PRESETS[existing.size % ChoiceColors.PRESETS.size]
}

/** At most this many UTF-16 units in an emoji icon (ZWJ sequences, skin tones and flags fit). */
const val MAX_CHOICE_EMOJI_LENGTH: Int = 32

/**
 * True if [icon] can be a choice's icon: a Material Symbols name (as a type's icon, [isValidTypeIcon]) or an emoji:
 * 1–[MAX_CHOICE_EMOJI_LENGTH] UTF-16 units, no whitespace or control characters, at least one non-ASCII character (so
 * the two forms never overlap: a symbol name is ASCII only).
 */
fun isValidChoiceIcon(icon: String): Boolean {
    if (isValidTypeIcon(icon)) return true
    if (icon.isEmpty() || icon.length > MAX_CHOICE_EMOJI_LENGTH) return false
    if (icon.any { it.isWhitespace() || it.isISOControl() }) return false
    return icon.any { it.code > 0x7F }
}

/** The select a value type declares, directly or as the element of (nested) lists ("multi-select"); null otherwise. */
val ValueType.declaredSelect: ValueType.Select?
    get() = when (this) {
        is ValueType.Select -> this
        is ValueType.ListOf -> element.declaredSelect
        else -> null
    }

/** This value type with its [declaredSelect] replaced by [transform]'s result; unchanged without one. */
fun ValueType.mapDeclaredSelect(transform: (ValueType.Select) -> ValueType.Select): ValueType = when (this) {
    is ValueType.Select -> transform(this)
    is ValueType.ListOf -> copy(element = element.mapDeclaredSelect(transform))
    else -> this
}

/**
 * What a whole-list retype (`property.setValueType`) stores when [stored] is the property's current type: [incoming],
 * where each choice that already exists (same id) keeps its stored colour and icon. Styles change only through
 * `property.setChoiceColor` / `property.setChoiceIcon`, so a retype planned from a stale list (another device's
 * concurrent "Add choice", an older client that doesn't know styles) never wipes them. New choices keep their own
 * (an undo that brings a removed choice back restores its style).
 */
fun keepChoiceStyles(stored: ValueType, incoming: ValueType): ValueType {
    val storedChoices = stored.declaredSelect?.choices?.associateBy { it.id } ?: return incoming
    if (incoming.declaredSelect == null) return incoming
    return incoming.mapDeclaredSelect { select ->
        select.copy(
            choices = select.choices.map { choice ->
                val old = storedChoices[choice.id] ?: return@map choice
                choice.copy(color = old.color, icon = old.icon)
            },
        )
    }
}

/**
 * [choices] with [choiceId] moved right after [afterChoiceId] (null: first); null if that changes nothing or can't be
 * done: the choice or the anchor is gone (a concurrent removal), or the anchor is the choice itself. Deterministic, so
 * every replica orders alike.
 */
fun movedChoices(choices: List<SelectChoice>, choiceId: ChoiceId, afterChoiceId: ChoiceId?): List<SelectChoice>? {
    if (afterChoiceId == choiceId) return null
    val moving = choices.firstOrNull { it.id == choiceId } ?: return null
    val others = choices.filter { it.id != choiceId }
    val insertAt = if (afterChoiceId == null) 0 else others.indexOfFirst { it.id == afterChoiceId }.takeIf { it >= 0 }?.plus(1) ?: return null
    val moved = others.toMutableList().apply { add(insertAt, moving) }
    return if (moved == choices) null else moved
}

/** The choice right before [choiceId] in [choices] (null: it is first or not there). */
fun choiceBefore(choices: List<SelectChoice>, choiceId: ChoiceId): ChoiceId? {
    val index = choices.indexOfFirst { it.id == choiceId }
    return if (index <= 0) null else choices[index - 1].id
}

/**
 * The anchor for dropping the choice at [fromIndex] at [toIndex] of [choices] (the index it ends up at), for
 * `property.moveChoice`: the choice that will be right before it, null for first. Null pair if nothing moves.
 */
fun moveAnchor(choices: List<SelectChoice>, fromIndex: Int, toIndex: Int): Pair<ChoiceId, ChoiceId?>? {
    if (fromIndex !in choices.indices || fromIndex == toIndex) return null
    val others = choices.toMutableList().apply { removeAt(fromIndex) }
    val target = toIndex.coerceIn(0, others.size)
    return choices[fromIndex].id to others.getOrNull(target - 1)?.id
}
