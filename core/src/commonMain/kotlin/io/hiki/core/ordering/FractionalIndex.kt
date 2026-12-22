package io.hiki.core.ordering

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * Order key that allows inserting between any two keys without renumbering siblings.
 *
 * Port of the "fractional-indexing" scheme by rocicorp (David Greenspan's algorithm):
 * a variable-length base-62 integer part (its length is encoded in the head character,
 * `a`..`z` for non-negative and `A`..`Z` for negative) followed by a fractional part
 * that never ends in the zero digit. Keys compare correctly as plain strings.
 *
 * Serialized as the plain key string; decoding an invalid key fails (the constructor validates).
 */
@Serializable
@JvmInline
value class FractionalIndex(val key: String) : Comparable<FractionalIndex> {
    init {
        FractionalIndexing.validateOrderKey(key)
    }

    override fun compareTo(other: FractionalIndex): Int = key.compareTo(other.key)

    override fun toString(): String = key

    companion object {
        /** A key strictly between [before] and [after]; either may be null for an open end. */
        fun between(before: FractionalIndex?, after: FractionalIndex?): FractionalIndex =
            FractionalIndex(FractionalIndexing.keyBetween(before?.key, after?.key))

        /** [count] ascending keys strictly between [before] and [after]. */
        fun nBetween(before: FractionalIndex?, after: FractionalIndex?, count: Int): List<FractionalIndex> =
            FractionalIndexing.nKeysBetween(before?.key, after?.key, count).map(::FractionalIndex)

        /**
         * [count] ascending keys right after the item at [index] of [sorted] (ascending, ties allowed): between its key
         * and the next **greater** one. Two devices inserting at the same spot at the same time get the same key
         * ([between] is deterministic), and there is no key between two equal ones: the new items then go after all of
         * them (ordered by id there) instead of failing.
         */
        fun nAfter(sorted: List<FractionalIndex>, index: Int, count: Int): List<FractionalIndex> {
            val key = sorted[index]
            val next = (index + 1 until sorted.size).firstNotNullOfOrNull { sorted[it].takeIf { candidate -> candidate > key } }
            return nBetween(key, next, count)
        }

        /** One key right after the item at [index] of [sorted]; see [nAfter]. */
        fun after(sorted: List<FractionalIndex>, index: Int): FractionalIndex = nAfter(sorted, index, 1).single()

        /**
         * A key for a new item at [index] of [sorted] (between the items now at `index - 1` and `index`; `index` may be
         * `sorted.size`): between the greatest key before it that is smaller than the one at [index] and that key. With
         * equal keys around (see [nAfter]) it goes before all of them.
         */
        fun at(sorted: List<FractionalIndex>, index: Int): FractionalIndex = nAt(sorted, index, 1).single()

        /** [count] ascending keys for new items at [index] of [sorted]; see [at]. */
        fun nAt(sorted: List<FractionalIndex>, index: Int, count: Int): List<FractionalIndex> {
            val upper = sorted.getOrNull(index) ?: return nBetween(sorted.lastOrNull(), null, count)
            val lower = (index - 1 downTo 0).firstNotNullOfOrNull { sorted[it].takeIf { candidate -> candidate < upper } }
            return nBetween(lower, upper, count)
        }
    }
}

internal object FractionalIndexing {
    private const val DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val ZERO = '0'
    private val smallestInteger = "A" + ZERO.toString().repeat(26)

    fun keyBetween(before: String?, after: String?): String {
        if (before != null) validateOrderKey(before)
        if (after != null) validateOrderKey(after)
        if (before != null && after != null) {
            require(before < after) { "Keys out of order: $before >= $after" }
        }
        if (before == null) {
            if (after == null) return "a$ZERO"
            val afterInteger = integerPart(after)
            val afterFraction = after.substring(afterInteger.length)
            if (afterInteger == smallestInteger) return afterInteger + midpoint("", afterFraction)
            if (afterInteger < after) return afterInteger
            return decrementInteger(afterInteger)
                ?: throw IllegalArgumentException("Cannot generate a key before $after")
        }
        if (after == null) {
            val beforeInteger = integerPart(before)
            val beforeFraction = before.substring(beforeInteger.length)
            return incrementInteger(beforeInteger) ?: (beforeInteger + midpoint(beforeFraction, null))
        }
        val beforeInteger = integerPart(before)
        val beforeFraction = before.substring(beforeInteger.length)
        val afterInteger = integerPart(after)
        val afterFraction = after.substring(afterInteger.length)
        if (beforeInteger == afterInteger) return beforeInteger + midpoint(beforeFraction, afterFraction)
        val incremented = incrementInteger(beforeInteger)
            ?: throw IllegalArgumentException("Cannot increment $beforeInteger")
        if (incremented < after) return incremented
        return beforeInteger + midpoint(beforeFraction, null)
    }

    fun nKeysBetween(before: String?, after: String?, count: Int): List<String> {
        require(count >= 0)
        if (count == 0) return emptyList()
        if (count == 1) return listOf(keyBetween(before, after))
        if (after == null) {
            val keys = ArrayList<String>(count)
            var previous = before
            repeat(count) {
                val next = keyBetween(previous, null)
                keys.add(next)
                previous = next
            }
            return keys
        }
        if (before == null) {
            val keys = ArrayList<String>(count)
            var next = after
            repeat(count) {
                val previous = keyBetween(null, next)
                keys.add(previous)
                next = previous
            }
            return keys.reversed()
        }
        val middleIndex = count / 2
        val middle = keyBetween(before, after)
        return nKeysBetween(before, middle, middleIndex) + middle + nKeysBetween(middle, after, count - middleIndex - 1)
    }

    /** Midpoint of two fractional parts; [after] null means "1.0". */
    private fun midpoint(before: String, after: String?): String {
        if (after != null) require(before < after) { "Fractions out of order" }
        require(!before.endsWith(ZERO) && after?.endsWith(ZERO) != true) { "Trailing zero" }
        if (after != null) {
            var commonLength = 0
            while ((before.getOrNull(commonLength) ?: ZERO) == after[commonLength]) commonLength++
            if (commonLength > 0) {
                return after.substring(0, commonLength) +
                    midpoint(before.substring(minOf(commonLength, before.length)), after.substring(commonLength))
            }
        }
        val digitBefore = if (before.isNotEmpty()) DIGITS.indexOf(before[0]) else 0
        val digitAfter = if (after != null) DIGITS.indexOf(after[0]) else DIGITS.length
        if (digitAfter - digitBefore > 1) {
            val middleDigit = (digitBefore + digitAfter + 1) / 2
            return DIGITS[middleDigit].toString()
        }
        if (after != null && after.length > 1) return after.substring(0, 1)
        return DIGITS[digitBefore] + midpoint(if (before.isNotEmpty()) before.substring(1) else "", null)
    }

    private fun integerLength(head: Char): Int = when (head) {
        in 'a'..'z' -> head - 'a' + 2
        in 'A'..'Z' -> 'Z' - head + 2
        else -> throw IllegalArgumentException("Invalid order key head: $head")
    }

    private fun integerPart(key: String): String {
        val length = integerLength(key[0])
        require(length <= key.length) { "Invalid order key: $key" }
        return key.substring(0, length)
    }

    fun validateOrderKey(key: String) {
        require(key.isNotEmpty()) { "Empty order key" }
        require(key.all { it in DIGITS }) { "Invalid characters in order key: $key" }
        require(key != smallestInteger) { "Invalid order key: $key" }
        val integer = integerPart(key)
        require(!key.substring(integer.length).endsWith(ZERO)) { "Order key has trailing zero: $key" }
    }

    private fun incrementInteger(integer: String): String? {
        val head = integer[0]
        val digits = integer.substring(1).toCharArray().toMutableList()
        var carry = true
        var position = digits.size - 1
        while (carry && position >= 0) {
            val digitValue = DIGITS.indexOf(digits[position]) + 1
            if (digitValue == DIGITS.length) {
                digits[position] = ZERO
            } else {
                digits[position] = DIGITS[digitValue]
                carry = false
            }
            position--
        }
        if (carry) {
            if (head == 'Z') return "a$ZERO"
            if (head == 'z') return null
            val newHead = head + 1
            if (newHead > 'a') digits.add(ZERO) else digits.removeAt(digits.size - 1)
            return newHead + digits.joinToString("")
        }
        return head + digits.joinToString("")
    }

    private fun decrementInteger(integer: String): String? {
        val head = integer[0]
        val digits = integer.substring(1).toCharArray().toMutableList()
        var borrow = true
        var position = digits.size - 1
        while (borrow && position >= 0) {
            val digitValue = DIGITS.indexOf(digits[position]) - 1
            if (digitValue == -1) {
                digits[position] = DIGITS.last()
            } else {
                digits[position] = DIGITS[digitValue]
                borrow = false
            }
            position--
        }
        if (borrow) {
            if (head == 'a') return "Z" + DIGITS.last()
            if (head == 'A') return null
            val newHead = head - 1
            if (newHead < 'Z') digits.add(DIGITS.last()) else digits.removeAt(digits.size - 1)
            return newHead + digits.joinToString("")
        }
        return head + digits.joinToString("")
    }
}
