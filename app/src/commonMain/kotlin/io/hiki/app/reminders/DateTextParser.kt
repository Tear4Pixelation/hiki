package io.hiki.app.reminders

import io.hiki.app.properties.CalendarDate

/**
 * What a typed or dictated English text says about a date and time (docs/scheduler.md §2.1), seen from [now].
 *
 * The parts may come in any order and without "in", "on" or "at": a date ("tomorrow", "fri", "the 25th", "25 dec",
 * "25.12."), a time ("15", "15:00", "3pm", "noon", "evening") or a span from now ("2 days", "an hour and a half").
 * Every word has to mean something: one unknown word, or two parts that contradict each other, and the answer is null
 * rather than a guess.
 *
 * - **24 hours:** 11 is 11:00 and 3 is 03:00; only am, pm, "afternoon" or "evening" make it a 12-hour time.
 * - **Day before month:** 5/6 is 5 June. 12/24 can only be 24 December.
 * - **A number alone** is an hour up to 23 and a day of the month from 24; "11th", "the 11" and "on 11" are the day.
 * - **Without a year or month** it is the next such day. A date without a time is at 09:00.
 */
internal class DateTextParser(private val now: WallTime) {
    sealed interface Meaning {
        data class At(val time: WallTime) : Meaning

        /** This many minutes after now. */
        data class After(val minutes: Long) : Meaning
    }

    private data class Clock(val hour: Int, val minute: Int)

    private enum class DayPart(val hour: Int) { Morning(9), Afternoon(15), Evening(18), Night(20) }

    /** A number whose role the words around it haven't settled. */
    private class LooseNumber(val value: Int, val position: Int, val digits: Int)

    /** Two parts that can't both be meant. */
    private class Contradiction : Exception()

    // What the text said so far.
    private var clock: Clock? = null
    private var dayPart: DayPart? = null
    private var dayOffset: Long? = null
    private var weekday: Int? = null
    private var nextWeek = false
    private var nextMonth = false
    private var day: Int? = null
    private var month: Int? = null
    private var year: Int? = null
    private var spanDays: Long? = null
    private var spanMonths: Long? = null
    private var spanMinutes: Long? = null
    private val loose = ArrayList<LooseNumber>()

    fun parse(input: String): Meaning? = try {
        val words = wordsOf(input)
        if (read(words)) {
            placeLooseNumbers()
            meaning()
        } else {
            null
        }
    } catch (_: Contradiction) {
        null
    }

    // region Reading the words

    private fun wordsOf(input: String): List<String> {
        val text = input.trim().lowercase()
            .replace('’', '\'')
            .replace(Regex("([ap])\\.\\s?m\\b\\.?"), "$1m")
            .replace("o'clock", " oclock")
            .replace(Regex("[,;–—]|\\s-\\s"), " ")
            // "3 pm" → "3pm"; "2days", "1h30" → a number and a word.
            .replace(Regex("(\\d)\\s+([ap]m)\\b"), "$1$2")
            .replace(Regex("(\\d)(?!(?:st|nd|rd|th|am|pm)\\b)([a-z])"), "$1 $2")
            .replace(Regex("([a-z])(\\d)"), "$1 $2")
            .replace(Regex("\\b(the\\s+)?day after tomorrow\\b"), "overmorrow")
            .replace(Regex("\\bfrom now\\b"), "later")
            // "25 of december", "the 5th of next month"
            .replace(Regex("(\\d(?:st|nd|rd|th)?) of\\b"), "$1")
        // A sentence's full stop; "25." and "25.12." keep theirs.
        return text.split(Regex("\\s+")).map { if (ORDINAL.matches(it) || NUMERIC_DATE.matches(it)) it else it.removeSuffix(".") }.filter { it.isNotEmpty() }
    }

    /** Reads all [words]; false when one has no meaning here. */
    private fun read(words: List<String>): Boolean {
        var index = 0
        while (index < words.size) {
            val used = readSpan(words, index).takeIf { it > 0 }
                ?: readPastOrTo(words, index).takeIf { it > 0 }
                ?: readNext(words, index).takeIf { it > 0 }
                ?: if (readWord(words, index)) 1 else return false
            index += used
        }
        return true
    }

    /** "2 days", "an hour", "half an hour", "a couple of weeks", "an hour and a half": how many words it took, or 0. */
    private fun readSpan(words: List<String>, start: Int): Int {
        if (words[start] == "half" && words.getOrNull(start + 1) == "an" && words.getOrNull(start + 2) == "hour") {
            addSpanMinutes(30)
            return 3
        }
        var index = start
        if (words[index] in setOf("a", "the") && words.getOrNull(index + 1) in setOf("couple", "few")) index++
        val amount = words[index].toLongOrNull() ?: AMOUNTS[words[index]] ?: return 0
        index++
        if (words[index - 1] == "couple" && words.getOrNull(index) == "of") index++
        val unit = UNITS[words.getOrNull(index)] ?: return 0
        // "1 h 30": the minutes after the hours.
        val minutesAfter = words.getOrNull(index + 1)?.takeIf { unit == SpanUnit.Hour && it.length == 2 && UNITS[words.getOrNull(index + 2)] == null }
            ?.toLongOrNull()?.takeIf { it < 60 }
        val halfMore = unit == SpanUnit.Hour && words.drop(index + 1).take(3) == listOf("and", "a", "half")
        if (amount > MAX_SPAN) throw Contradiction()
        when (unit) {
            SpanUnit.Minute -> addSpanMinutes(amount)
            SpanUnit.Hour -> addSpanMinutes(amount * 60 + (minutesAfter ?: 0) + if (halfMore) 30 else 0)
            SpanUnit.Day -> spanDays = (spanDays ?: 0) + amount
            SpanUnit.Week -> spanDays = (spanDays ?: 0) + amount * 7
            SpanUnit.Month -> spanMonths = (spanMonths ?: 0) + amount
            SpanUnit.Year -> spanMonths = (spanMonths ?: 0) + amount * 12
        }
        index++
        if (minutesAfter != null) index++
        if (halfMore) index += 3
        return index - start
    }

    private fun addSpanMinutes(minutes: Long) {
        spanMinutes = (spanMinutes ?: 0) + minutes
    }

    /** "half past 3", "quarter to 4", "10 past 9". */
    private fun readPastOrTo(words: List<String>, start: Int): Int {
        val minutes = when (words[start]) {
            "half" -> 30
            "quarter" -> 15
            else -> numberOf(words[start])?.takeIf { it in 1..59 } ?: return 0
        }
        val isPast = when (words.getOrNull(start + 1)) {
            "past" -> true
            "to" -> false
            else -> return 0
        }
        val hourWord = words.getOrNull(start + 2) ?: return 0
        val hour = clockOf(hourWord)?.takeIf { it.minute == 0 }?.hour ?: numberOf(hourWord)?.takeIf { it in 0..23 } ?: return 0
        setClock(if (isPast) Clock(hour, minutes) else Clock((hour + 23) % 24, 60 - minutes))
        return 3
    }

    /** "next week", "next month"; "next" and "this" before a weekday say nothing new: it's the coming one. */
    private fun readNext(words: List<String>, index: Int): Int {
        if (words[index] !in setOf("next", "this", "coming")) return 0
        val following = words.getOrNull(index + 1) ?: return 0
        return when {
            words[index] == "next" && following == "week" -> 2.also { nextWeek = true }
            words[index] == "next" && following == "month" -> 2.also { nextMonth = true }
            weekdayOf(following) != null -> 1
            words[index] == "this" && following in DAY_PARTS -> 1.also { setDayOffset(0) }
            else -> 0
        }
    }

    private fun readWord(words: List<String>, index: Int): Boolean {
        val word = words[index]
        val before = words.getOrNull(index - 1)
        clockOf(word)?.let { return true.also { _ -> setClock(it) } }
        if (readNumericDate(word, before)) return true
        ORDINAL.matchEntire(word)?.let { return true.also { _ -> setDay(it.groupValues[1].toInt()) } }
        numberOf(word)?.let { number ->
            when {
                // "in 5" waits for its unit.
                before == "in" -> return false
                words.getOrNull(index + 1) == "oclock" || before == "at" -> setClock(hourOnly(number))
                before == "the" || (before == "on" && word[0].isDigit()) -> setDay(number)
                else -> loose += LooseNumber(number, index, word.length.takeIf { word[0].isDigit() } ?: 1)
            }
            return true
        }
        when (word) {
            "today" -> setDayOffset(0)
            "tomorrow", "tmr", "tmrw", "tmw" -> setDayOffset(1)
            "overmorrow" -> setDayOffset(2)
            "noon", "midday" -> setClock(Clock(12, 0))
            "tonight" -> {
                setDayOffset(0)
                setDayPart(DayPart.Night)
            }
            in DAY_PARTS -> setDayPart(DAY_PARTS.getValue(word))
            // "oclock" has a number before it, or it means nothing.
            "oclock" -> return before != null && numberOf(before) != null
            "later" -> return spanDays != null || spanMonths != null || spanMinutes != null
            in FILLERS -> Unit
            else -> {
                weekdayOf(word)?.let { return true.also { _ -> setWeekday(it) } }
                monthOf(word)?.let { found ->
                    if (month != null) throw Contradiction()
                    month = found
                    monthPosition = index
                    return true
                }
                return readMisspelled(word, index)
            }
        }
        return true
    }

    private var monthPosition = -1

    /** "tommorow", "wendesday": a long word one or two slips away from exactly one of the known ones. */
    private fun readMisspelled(word: String, index: Int): Boolean {
        if (word.length < 6 || !word.all { it in 'a'..'z' }) return false
        val closest = LONG_WORDS.map { it to editDistance(word, it) }.filter { (known, distance) -> distance <= if (known.length >= 8) 2 else 1 }
        val known = closest.minByOrNull { it.second } ?: return false
        if (closest.count { it.second == known.second } > 1) return false
        return readWord(List(index) { "" } + known.first, index)
    }

    /** "25.12.", "25.12.2026", "5/6", "25-12-2026", "2026-12-25"; a dotted time ("15.30") where it can't be a date. */
    private fun readNumericDate(word: String, before: String?): Boolean {
        CalendarDate.parse(word)?.let { date ->
            setDate(date.day, date.month, date.year)
            return true
        }
        val match = NUMERIC_DATE.matchEntire(word) ?: return false
        val (firstText, separator, secondText, yearText) = match.destructured
        val first = firstText.toInt()
        val second = secondText.toInt()
        val looksLikeTime = separator == "." && yearText.isEmpty() && !word.endsWith('.') && secondText.length == 2 && first <= 23 && second <= 59
        if (looksLikeTime && (before == "at" || second !in 1..12 || hasDate())) {
            setClock(Clock(first, second))
            return true
        }
        val givenYear = yearText.toIntOrNull()?.let { if (it < 100) 2000 + it else it }
        when {
            second in 1..12 -> setDate(first, second, givenYear)
            // Month first only where nothing else is possible: 12/24.
            separator == "/" && first in 1..12 -> setDate(second, first, givenYear)
            else -> return false
        }
        return true
    }

    private fun clockOf(word: String): Clock? {
        val match = CLOCK.matchEntire(word) ?: return null
        val (hourText, minuteText, half) = match.destructured
        if (minuteText.isEmpty() && half.isEmpty()) return null
        val hour = hourText.toInt()
        val minute = minuteText.ifEmpty { "0" }.toInt()
        if (minute > 59 || hour > 23 || (half.isNotEmpty() && hour !in 1..12)) throw Contradiction()
        return Clock(if (half.isEmpty()) hour else hour % 12 + if (half == "pm") 12 else 0, minute)
    }

    private fun numberOf(word: String): Int? = word.takeIf { it.length <= 4 }?.toIntOrNull()?.takeIf { it >= 0 } ?: NUMBER_WORDS[word]

    private fun weekdayOf(word: String): Int? = WEEKDAY_SHORT[word]
        ?: ReminderTimes.LONG_WEEKDAYS.indexOfFirst { word.length >= 3 && it.lowercase().startsWith(word) }.takeIf { it >= 0 }

    private fun monthOf(word: String): Int? = MONTH_NAMES.indexOfFirst { word.length >= 3 && it.startsWith(word.removeSuffix(".")) }.takeIf { it >= 0 }?.plus(1)

    // endregion

    // region Collecting the parts (each at most once)

    private fun hasDate(): Boolean = dayOffset != null || weekday != null || day != null || nextWeek || spanDays != null || spanMonths != null

    private fun setClock(value: Clock) {
        if (clock != null) throw Contradiction()
        clock = value
    }

    private fun hourOnly(number: Int): Clock = if (number in 0..23) Clock(number, 0) else throw Contradiction()

    private fun setDayPart(value: DayPart) {
        if (dayPart != null) throw Contradiction()
        dayPart = value
    }

    private fun setDayOffset(value: Long) {
        if (dayOffset != null && dayOffset != value) throw Contradiction()
        dayOffset = value
    }

    private fun setWeekday(value: Int) {
        if (weekday != null) throw Contradiction()
        weekday = value
    }

    private fun setDay(value: Int) {
        if (day != null || value !in 1..31) throw Contradiction()
        day = value
    }

    private fun setDate(newDay: Int, newMonth: Int, newYear: Int?) {
        if (month != null) throw Contradiction()
        setDay(newDay)
        month = newMonth
        year = newYear
    }

    /** Gives the bare numbers their role: the day beside a month, a year, then the time, then a day. */
    private fun placeLooseNumbers() {
        if (month != null && day == null) {
            val dayNumber = loose.firstOrNull { it.position == monthPosition - 1 && it.value in 1..31 }
                ?: loose.firstOrNull { it.position > monthPosition && it.value in 1..31 }
                ?: throw Contradiction()
            loose.remove(dayNumber)
            setDay(dayNumber.value)
        }
        if (month != null && year == null) {
            loose.firstOrNull { it.digits == 4 && it.value in 2000..2099 }?.let {
                loose.remove(it)
                year = it.value
            }
        }
        // "25 11": the 25th at 11.
        if (!hasDate() && loose.isNotEmpty() && loose[0].value in 24..31) setDay(loose.removeAt(0).value)
        if (loose.isEmpty()) return
        val first = loose[0]
        val second = loose.getOrNull(1)
        when {
            // "fri 25": a day no hour can be.
            second == null && first.value in 24..31 && weekday != null && day == null -> setDay(first.value)
            second == null && first.digits == 4 && first.value / 100 <= 23 && first.value % 100 <= 59 && (hasDate() || first.value !in 1900..2099) ->
                setClock(Clock(first.value / 100, first.value % 100))
            second == null && first.digits <= 2 -> setClock(hourOnly(first.value))
            // "15 30". "11 15" without a date could be the 11th at 15, so it isn't guessed.
            loose.size == 2 && second != null && second.digits == 2 && second.position == first.position + 1 && first.value <= 23 &&
                second.value <= 59 && (hasDate() || second.value >= 24) -> setClock(Clock(first.value, second.value))
            else -> throw Contradiction()
        }
    }

    // endregion

    // region What the parts mean together

    private fun meaning(): Meaning? {
        val minutes = spanMinutes
        if (minutes != null) {
            // "2 days 3 hours" counts from now; "an hour" can't be tomorrow or at 15:00.
            if (clock != null || dayPart != null || spanMonths != null || dayOffset != null || weekday != null || day != null || nextWeek || nextMonth) return null
            val total = minutes + (spanDays ?: 0) * 1440
            return if (total in 1..MAX_SPAN) Meaning.After(total) else null
        }
        val time = clockWithDayPart()
        if (spanDays != null || spanMonths != null) return Meaning.At(spanTime(time) ?: return null)
        if (!hasDate()) {
            if (month != null || nextMonth || time == null) return null
            return Meaning.At(WallTime(if (isPast(now.date, time)) plusDays(now.date, 1) else now.date, time.hour, time.minute))
        }
        val date = date(time) ?: return null
        val shown = time ?: Clock(ReminderTimes.DEFAULT_HOUR, 0)
        return Meaning.At(WallTime(date, shown.hour, shown.minute))
    }

    /** "3 in the afternoon" is 15:00; "evening" alone is 18:00. */
    private fun clockWithDayPart(): Clock? {
        val part = dayPart ?: return clock
        val given = clock ?: return Clock(part.hour, 0)
        if (part == DayPart.Morning) return if (given.hour < 12) given else throw Contradiction()
        // "tonight at 1" is tomorrow's 01:00 to some: no guess.
        val spoken = when (part) {
            DayPart.Afternoon -> 1..6
            DayPart.Evening -> 4..11
            else -> 6..11
        }
        return if (given.hour >= 12) given else if (given.hour in spoken) given.copy(hour = given.hour + 12) else throw Contradiction()
    }

    /** "2 days" keeps the time of day it is now; "2 days 15:00" doesn't. */
    private fun spanTime(time: Clock?): WallTime? {
        if (dayOffset != null || weekday != null || day != null || nextWeek || nextMonth) return null
        val days = spanDays ?: 0
        val months = spanMonths ?: 0
        if (days + months <= 0 || days * 1440 > MAX_SPAN || months > 60) return null
        val monthIndex = now.date.year * 12L + now.date.month - 1 + months
        val year = (monthIndex / 12).toInt()
        val month = (monthIndex % 12).toInt() + 1
        val sameDay = CalendarDate(year, month, now.date.day.coerceAtMost(CalendarDate.daysInMonth(year, month)))
        return WallTime(plusDays(sameDay, days), time?.hour ?: now.hour ?: ReminderTimes.DEFAULT_HOUR, time?.minute ?: now.minute)
    }

    private fun date(time: Clock?): CalendarDate? {
        val today = now.date
        val dayNumber = day
        val offset = dayOffset
        if (offset != null) {
            // "tomorrow, the 24th": fine when it's true.
            val date = plusDays(today, offset)
            val agrees = (dayNumber == null || dayNumber == date.day) && (month == null || month == date.month) &&
                (weekday == null || weekday == date.mondayBasedWeekday) && !nextWeek && !nextMonth
            return date.takeIf { agrees }
        }
        if (nextWeek) {
            if (dayNumber != null || nextMonth) return null
            return plusDays(today, (7 - today.mondayBasedWeekday + (weekday ?: 0)).toLong())
        }
        if (dayNumber == null) {
            if (nextMonth) return null
            val wanted = weekday ?: return null
            return plusDays(today, (wanted - today.mondayBasedWeekday + 6).mod(7) + 1L)
        }
        return numberedDate(dayNumber, time)
    }

    /** The next date with this day number that fits the month, year and weekday given. */
    private fun numberedDate(dayNumber: Int, time: Clock?): CalendarDate? {
        val today = now.date
        val thisMonth = today.year * 12 + today.month - 1
        fun dateIn(monthIndex: Int): CalendarDate? {
            val year = monthIndex / 12
            val month = monthIndex % 12 + 1
            return if (dayNumber <= CalendarDate.daysInMonth(year, month)) CalendarDate(year, month, dayNumber) else null
        }
        val givenMonth = month
        val givenYear = year
        if (nextMonth && givenMonth != null) return null
        val candidates = when {
            givenMonth != null && givenYear != null -> listOf(givenYear * 12 + givenMonth - 1)
            // Up to 8 years: 29 February.
            givenMonth != null -> (0..8).map { (today.year + it) * 12 + givenMonth - 1 }
            nextMonth -> listOf(thisMonth + 1)
            else -> (0..14).map { thisMonth + it }
        }
        val coming = candidates.mapNotNull(::dateIn).filter { date ->
            givenYear != null || date > today || (date == today && (givenMonth != null || time == null || !isPast(date, time)))
        }
        val wantedWeekday = weekday ?: return coming.firstOrNull()
        // "fri 25 dec" has to be true this time; "fri 13th" is the next one that is.
        return if (givenMonth != null) coming.firstOrNull()?.takeIf { it.mondayBasedWeekday == wantedWeekday } else coming.firstOrNull { it.mondayBasedWeekday == wantedWeekday }
    }

    private fun isPast(date: CalendarDate, time: Clock): Boolean =
        date == now.date && time.hour * 60 + time.minute <= (now.hour ?: 0) * 60 + now.minute

    private fun plusDays(date: CalendarDate, days: Long): CalendarDate = ReminderTimes.addDays(date, days)

    // endregion

    private enum class SpanUnit { Minute, Hour, Day, Week, Month, Year }

    private companion object {
        /** Five years, in minutes. */
        const val MAX_SPAN = 5L * 366 * 1440

        val CLOCK = Regex("(\\d{1,2})(?::(\\d{2}))?(am|pm)?")
        val ORDINAL = Regex("(\\d{1,2})(?:st|nd|rd|th|\\.)")
        val NUMERIC_DATE = Regex("(\\d{1,2})([./-])(\\d{1,2})(?:[./-](\\d{4}|\\d{2})?)?")

        val NUMBER_WORDS = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve")
            .withIndex().associate { (index, word) -> word to index + 1 }

        val AMOUNTS = NUMBER_WORDS.mapValues { it.value.toLong() } +
            mapOf("a" to 1L, "an" to 1L, "couple" to 2L, "few" to 3L, "fifteen" to 15L, "twenty" to 20L, "thirty" to 30L, "forty" to 40L, "fifty" to 50L)

        val UNITS: Map<String?, SpanUnit> = buildMap {
            listOf("m", "min", "mins", "minute", "minutes").forEach { put(it, SpanUnit.Minute) }
            listOf("h", "hr", "hrs", "hour", "hours").forEach { put(it, SpanUnit.Hour) }
            listOf("d", "day", "days").forEach { put(it, SpanUnit.Day) }
            listOf("w", "wk", "wks", "week", "weeks").forEach { put(it, SpanUnit.Week) }
            listOf("mo", "month", "months").forEach { put(it, SpanUnit.Month) }
            listOf("y", "yr", "yrs", "year", "years").forEach { put(it, SpanUnit.Year) }
        }

        val DAY_PARTS = mapOf("morning" to DayPart.Morning, "afternoon" to DayPart.Afternoon, "evening" to DayPart.Evening, "night" to DayPart.Night)

        /** Words that only join the others. */
        val FILLERS = setOf("in", "on", "at", "the", "of", "by", "and", "around", "about")

        val WEEKDAY_SHORT = mapOf("weds" to 2)

        val MONTH_NAMES = listOf(
            "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
        )

        val LONG_WORDS = listOf("tomorrow") + ReminderTimes.LONG_WEEKDAYS.map { it.lowercase() } + MONTH_NAMES.filter { it.length >= 6 }

        /** Letters to add, drop or change, a swap of two neighbours counting as one. */
        fun editDistance(first: String, second: String): Int {
            val distances = Array(first.length + 1) { row -> IntArray(second.length + 1) { column -> if (row == 0) column else if (column == 0) row else 0 } }
            for (row in 1..first.length) {
                for (column in 1..second.length) {
                    val change = if (first[row - 1] == second[column - 1]) 0 else 1
                    var best = minOf(distances[row - 1][column] + 1, distances[row][column - 1] + 1, distances[row - 1][column - 1] + change)
                    if (row > 1 && column > 1 && first[row - 1] == second[column - 2] && first[row - 2] == second[column - 1]) {
                        best = minOf(best, distances[row - 2][column - 2] + 1)
                    }
                    distances[row][column] = best
                }
            }
            return distances[first.length][second.length]
        }
    }
}
