package io.hiki.server

import io.hiki.server.crypto.XCHACHA20_POLY1305_KEY_BYTES
import io.hiki.server.crypto.XChaCha20Poly1305
import io.hiki.server.crypto.secureRandomBytes
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** File name of the server's secret key (cursor sealing, A18) inside the data directory. */
const val SERVER_SECRET_FILE_NAME = "server-secret.key"

/**
 * Reads the 32-byte secret from [SERVER_SECRET_FILE_NAME] in [dataDirectory], or creates it on first start (created
 * empty, limited to its owner (0600), then written, like the access token). Never logged. Losing it only costs every
 * replica one full feed (their cursors stop opening).
 */
fun loadOrCreateServerSecret(dataDirectory: String): ByteArray {
    val path = Path(dataDirectory, SERVER_SECRET_FILE_NAME)
    if (SystemFileSystem.exists(path)) {
        tightenSecretFile(path)
        val secret = SystemFileSystem.source(path).buffered().use { it.readByteArray() }
        check(secret.size == XCHACHA20_POLY1305_KEY_BYTES) { "The secret file $path is not 32 bytes; delete it to create a new one" }
        return secret
    }
    val secret = secureRandomBytes(XCHACHA20_POLY1305_KEY_BYTES)
    SystemFileSystem.sink(path).close()
    restrictToOwner(path.toString(), isDirectory = false)
    SystemFileSystem.sink(path).buffered().use { it.write(secret) }
    return secret
}

/** A fresh random secret (tests, and servers without a data directory). */
fun newServerSecret(): ByteArray = secureRandomBytes(XCHACHA20_POLY1305_KEY_BYTES)

/**
 * What a feed cursor says (A18): the replica, the CVR generation the replica holds once it applied that feed, the
 * server sequence its rows reached ([throughSequence], never shown to the client), and the device's confirmed device
 * sequence then (the floor of the next feed's `rejected` list).
 */
internal data class FeedCursor(
    val replicaId: String,
    val generation: Long,
    val throughSequence: Long,
    val confirmedDeviceSequence: Long,
    /**
     * Issued with a feed that left comments out (an OPS-21 client, docs/comments.md §8): sealed with its own format
     * byte, so a server before comments refuses it (a full feed, safe) and a client that takes comments starts over.
     */
    val withoutComments: Boolean = false,
    /**
     * Issued to a client before live titles (OPS < 24, docs/rtc-r5.md §6): it stores page rows without their title
     * state, so a client that has them (an updated app presenting this cursor) gets the whole state again. A cursor
     * [withoutComments] is always this too (an OPS-21 client). Its own format byte; an older server refuses it (safe).
     */
    val withoutTitleStates: Boolean = withoutComments,
    /**
     * Issued to a client before canvases (OPS < 26, docs/canvas.md §2): it stores page and block rows without their
     * layout and placement, so a client that keeps them gets the whole state again. A cursor [withoutTitleStates] is
     * always this too. Its own format byte; an older server refuses it (safe).
     */
    val withoutCanvas: Boolean = withoutTitleStates,
    /**
     * Issued with a feed that left iterations out (OPS < 27, docs/iterations.md §7.7): a client that takes them (the
     * same install after an update) gets the whole state again, which brings the iteration rows it never received. A
     * cursor [withoutCanvas] is always this too. Its own format byte; an older server refuses it (safe).
     */
    val withoutIterations: Boolean = withoutCanvas,
)

/**
 * Seals and opens [FeedCursor]s (A18, **proposed** (32)): XChaCha20-Poly1305 under the server secret, base64url
 * without padding, fixed length (41 plaintext bytes, sealed 81 → 108 characters). The associated data binds the workspace and
 * its incarnation, so a cursor of another workspace or of the workspace before a restore (A33) doesn't open and the
 * replica gets a full feed. A cursor that doesn't open counts as none.
 */
@OptIn(ExperimentalEncodingApi::class, ExperimentalUuidApi::class)
internal class FeedCursorSealer(private val secret: ByteArray, workspaceId: String, incarnation: String) {
    private val associatedData = "hiki-feed-cursor/1/$workspaceId/$incarnation".encodeToByteArray()

    fun seal(cursor: FeedCursor): String {
        val plaintext = ByteArray(PLAINTEXT_BYTES)
        plaintext[0] = when {
            cursor.withoutComments -> FORMAT_WITHOUT_COMMENTS
            cursor.withoutTitleStates -> FORMAT_WITHOUT_TITLE_STATES
            cursor.withoutCanvas -> FORMAT_WITHOUT_CANVAS
            cursor.withoutIterations -> FORMAT_WITHOUT_ITERATIONS
            else -> FORMAT
        }
        Uuid.parse(cursor.replicaId).toByteArray().copyInto(plaintext, 1)
        writeLong(plaintext, 17, cursor.generation)
        writeLong(plaintext, 25, cursor.throughSequence)
        writeLong(plaintext, 33, cursor.confirmedDeviceSequence)
        return encoding.encode(XChaCha20Poly1305.seal(secret, plaintext, associatedData))
    }

    /** The cursor in [sealed], or null if it is empty, malformed, tampered or of another workspace or incarnation. */
    fun open(sealed: String?): FeedCursor? {
        if (sealed.isNullOrEmpty() || sealed.length > MAX_SEALED_LENGTH) return null
        val bytes = try {
            encoding.decode(sealed)
        } catch (malformed: IllegalArgumentException) {
            return null
        }
        val plaintext = XChaCha20Poly1305.open(secret, bytes, associatedData) ?: return null
        val formats = setOf(FORMAT, FORMAT_WITHOUT_COMMENTS, FORMAT_WITHOUT_TITLE_STATES, FORMAT_WITHOUT_CANVAS, FORMAT_WITHOUT_ITERATIONS)
        if (plaintext.size != PLAINTEXT_BYTES || plaintext[0] !in formats) return null
        val cursor = FeedCursor(
            replicaId = Uuid.fromByteArray(plaintext.copyOfRange(1, 17)).toString(),
            generation = readLong(plaintext, 17),
            throughSequence = readLong(plaintext, 25),
            confirmedDeviceSequence = readLong(plaintext, 33),
            withoutComments = plaintext[0] == FORMAT_WITHOUT_COMMENTS,
            withoutTitleStates = plaintext[0] == FORMAT_WITHOUT_COMMENTS || plaintext[0] == FORMAT_WITHOUT_TITLE_STATES,
            withoutCanvas = plaintext[0] != FORMAT && plaintext[0] != FORMAT_WITHOUT_ITERATIONS,
            withoutIterations = plaintext[0] != FORMAT,
        )
        return cursor.takeIf { it.generation >= 0 && it.throughSequence >= 0 && it.confirmedDeviceSequence >= 0 }
    }

    private fun writeLong(target: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) target[offset + i] = (value ushr (56 - 8 * i)).toByte()
    }

    private fun readLong(source: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (source[offset + i].toLong() and 0xFF)
        return value
    }

    private companion object {
        const val FORMAT: Byte = 1

        /** [FeedCursor.withoutComments]: the same layout, issued with a feed that left comments out. */
        const val FORMAT_WITHOUT_COMMENTS: Byte = 2

        /** [FeedCursor.withoutTitleStates] (and not without comments): an OPS-22 or OPS-23 client's. */
        const val FORMAT_WITHOUT_TITLE_STATES: Byte = 3

        /** [FeedCursor.withoutCanvas] (and nothing older): an OPS-24 or OPS-25 client's. */
        const val FORMAT_WITHOUT_CANVAS: Byte = 4

        /** [FeedCursor.withoutIterations] (and nothing older): an OPS-26 client's. */
        const val FORMAT_WITHOUT_ITERATIONS: Byte = 5
        const val PLAINTEXT_BYTES = 41
        const val MAX_SEALED_LENGTH = 256
        val encoding = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    }
}
