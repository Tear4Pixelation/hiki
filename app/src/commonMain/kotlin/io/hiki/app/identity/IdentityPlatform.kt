package io.hiki.app.identity

/**
 * A file the user picked for an icon: its name (for "ontic-labs.png · 412 KB"), its bytes, and its real [size] (a
 * platform may read only the first bytes of a file over the 1 MB limit).
 */
class PickedImage(val name: String, val bytes: ByteArray, val size: Long = bytes.size.toLong())

/**
 * What the identity screens need from the platform: the image picker for the workspace icon (the platform file picker,
 * PNG, JPEG and WebP) and the word for this device in first run ("computer" or "phone").
 */
interface IdentityPlatform {
    /** Opens the platform file picker; null when the user cancelled (or the platform has none). */
    suspend fun pickImage(): PickedImage?

    /** "Use Hiki on this computer only" / "…phone only". */
    val deviceWord: String
}

/** Days since 1970-01-01 to (year, month, day) in UTC (Howard Hinnant's civil_from_days). */
internal fun civilDate(epochMillis: Long): Triple<Int, Int, Int> {
    val days = epochMillis.floorDiv(86_400_000L) + 719_468
    val era = days.floorDiv(146_097L)
    val dayOfEra = days - era * 146_097
    val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val shiftedMonth = (5 * dayOfYear + 2) / 153
    val day = (dayOfYear - (153 * shiftedMonth + 2) / 5 + 1).toInt()
    val month = (if (shiftedMonth < 10) shiftedMonth + 3 else shiftedMonth - 9).toInt()
    val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
    return Triple(year, month, day)
}

/**
 * "14 October" (UTC; the year only when it isn't [currentYear]), in the account's date format
 * ([io.hiki.app.settings.HikiDateTime.dayAndMonth]: the numeric formats write the whole date).
 */
internal fun dayAndMonth(epochMillis: Long, currentYear: Int? = null): String {
    val dates = io.hiki.app.settings.HikiDateTime
    return dates.dayAndMonth(dates.dayOf(epochMillis), currentYear)
}

/** "412 KB", "2.4 MB" (decimal units, as the server's 1 MB limit). */
internal fun fileSizeText(bytes: Long): String = when {
    bytes < 1_000 -> "$bytes bytes"
    bytes < 1_000_000 -> "${bytes / 1_000} KB"
    else -> {
        val tenths = (bytes + 50_000) / 100_000
        "${tenths / 10}.${tenths % 10} MB"
    }
}
