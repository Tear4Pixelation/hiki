package io.hiki.server.crypto

/**
 * Time-based one-time passwords (RFC 6238 over RFC 4226): HMAC-SHA1, [DIGITS] digits, a [STEP_SECONDS]-second step,
 * accepting the previous, current and next step (accounts.md A2). Replay protection is the caller's: it stores the
 * last accepted step per credential and passes it as `lastAcceptedStep`.
 */
internal object Totp {
    const val DIGITS = 6
    const val STEP_SECONDS = 30L

    /** Steps accepted on either side of the current one (clock drift and typing time). */
    const val WINDOW_STEPS = 1

    /** Secret length (A2: 20 random bytes, the SHA-1 block-size recommendation of RFC 4226). */
    const val SECRET_BYTES = 20

    fun stepAt(epochSeconds: Long): Long = epochSeconds.floorDiv(STEP_SECONDS)

    /** The code for [step] (RFC 4226 §5.3, dynamic truncation), zero-padded to [digits]. */
    fun codeAt(secret: ByteArray, step: Long, digits: Int = DIGITS): String {
        val counter = ByteArray(8) { (step ushr (56 - 8 * it)).toByte() }
        val mac = hmacSha1(secret, counter)
        val offset = mac[mac.size - 1].toInt() and 0x0f
        val binary = ((mac[offset].toInt() and 0x7f) shl 24) or ((mac[offset + 1].toInt() and 0xff) shl 16) or
            ((mac[offset + 2].toInt() and 0xff) shl 8) or (mac[offset + 3].toInt() and 0xff)
        var modulus = 1
        repeat(digits) { modulus *= 10 }
        return (binary % modulus).toString().padStart(digits, '0')
    }

    /**
     * The step [code] is valid for at [epochSeconds], within the window, and **later than [lastAcceptedStep]** (a code
     * for that step or an earlier one is a replay); null if none. Every candidate step is compared in constant time.
     */
    fun verify(secret: ByteArray, code: String, epochSeconds: Long, lastAcceptedStep: Long?): Long? {
        val normalized = code.filter { !it.isWhitespace() }
        if (normalized.length != DIGITS || !normalized.all { it in '0'..'9' }) return null
        val current = stepAt(epochSeconds)
        var accepted: Long? = null
        for (step in (current - WINDOW_STEPS)..(current + WINDOW_STEPS)) {
            val matches = constantTimeEquals(codeAt(secret, step).encodeToByteArray(), normalized.encodeToByteArray())
            if (matches && accepted == null && (lastAcceptedStep == null || step > lastAcceptedStep)) accepted = step
        }
        return accepted
    }

    /** The `otpauth://` URI authenticator apps read from a QR code (Google Authenticator's key URI format). */
    fun keyUri(secret: ByteArray, issuer: String, accountName: String): String {
        val label = percentEncode("$issuer:$accountName")
        return "otpauth://totp/$label?secret=${Base32.encode(secret)}&issuer=${percentEncode(issuer)}" +
            "&algorithm=SHA1&digits=$DIGITS&period=$STEP_SECONDS"
    }

    private fun percentEncode(text: String): String = buildString {
        for (byte in text.encodeToByteArray()) {
            val value = byte.toInt() and 0xff
            val character = value.toChar()
            if (character.isLetterOrDigit() && value < 0x80 || character in "-._~") append(character)
            else append('%').append(value.toString(16).uppercase().padStart(2, '0'))
        }
    }
}

/** RFC 4648 base32 without padding (TOTP secrets and recovery codes). Decoding ignores case, spaces and dashes. */
internal object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(bytes: ByteArray): String = buildString {
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                append(ALPHABET[(buffer ushr (bits - 5)) and 0x1f])
                bits -= 5
            }
        }
        if (bits > 0) append(ALPHABET[(buffer shl (5 - bits)) and 0x1f])
    }

    fun decode(text: String): ByteArray? {
        val output = ArrayList<Byte>()
        var buffer = 0
        var bits = 0
        for (character in text) {
            if (character == ' ' || character == '-' || character == '=') continue
            val value = ALPHABET.indexOf(character.uppercaseChar())
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                output.add((buffer ushr (bits - 8)).toByte())
                bits -= 8
            }
            buffer = buffer and 0xff
        }
        return output.toByteArray()
    }
}
