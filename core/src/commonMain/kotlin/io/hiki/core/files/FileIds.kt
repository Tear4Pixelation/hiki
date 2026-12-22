package io.hiki.core.files

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The id of an uploaded file (docs/images.md §3): 32 lowercase hex digits, bound to the file's bytes by [FileIds.derive].
 * Written in pages as `hiki:file/<id>` ([HikiFileUrl]).
 */
@Serializable
@JvmInline
value class FileId(val value: String) {
    override fun toString(): String = value

    companion object {
        /** Hex digits of an id. */
        const val LENGTH: Int = 32

        fun isValid(text: String): Boolean = text.length == LENGTH && text.all { it in '0'..'9' || it in 'a'..'f' }

        /** [text] as an id, or null if it isn't one. */
        fun parse(text: String): FileId? = if (isValid(text)) FileId(text) else null
    }
}

/** The `hiki:file/<id>` URL scheme, consistent with `hiki:page/<uuid>` links. */
object HikiFileUrl {
    const val PREFIX: String = "hiki:file/"

    fun of(id: FileId): String = PREFIX + id.value

    /** The id of a `hiki:file/<id>` target, or null for anything else. */
    fun parse(target: String): FileId? = if (target.startsWith(PREFIX)) FileId.parse(target.substring(PREFIX.length)) else null
}

/**
 * How file ids are made: `hex(SHA-256("hiki-file-v1" || nonce || bytes)[0 until 16])`, with a 16-byte random [newNonce]
 * the inserting client makes. Unforgeable (no other bytes can get an id already in use), idempotent to upload, and the
 * nonce keeps the id from revealing the content (docs/images.md §3).
 */
object FileIds {
    const val NONCE_BYTES: Int = 16
    private val DOMAIN: ByteArray = "hiki-file-v1".encodeToByteArray()

    /** A fresh random nonce (from a cryptographically secure source, as `Uuid.random`). */
    @OptIn(ExperimentalUuidApi::class)
    fun newNonce(): ByteArray = Uuid.random().toByteArray()

    /** The id of [bytes] under [nonce] ([NONCE_BYTES] long). */
    fun derive(nonce: ByteArray, bytes: ByteArray): FileId {
        require(nonce.size == NONCE_BYTES) { "a nonce has $NONCE_BYTES bytes" }
        val input = ByteArray(DOMAIN.size + nonce.size + bytes.size)
        DOMAIN.copyInto(input)
        nonce.copyInto(input, DOMAIN.size)
        bytes.copyInto(input, DOMAIN.size + nonce.size)
        return FileId(Sha256.digest(input).copyOf(FileId.LENGTH / 2).toHexString())
    }

    /** True if [bytes] under [nonce] have id [id]. */
    fun matches(id: FileId, nonce: ByteArray, bytes: ByteArray): Boolean = nonce.size == NONCE_BYTES && derive(nonce, bytes) == id

    /** A nonce as 32 hex digits (the `Hiki-File-Nonce` header, the stored column). */
    fun nonceHex(nonce: ByteArray): String = nonce.toHexString()

    /** The nonce of [hex], or null unless it is exactly [NONCE_BYTES] bytes of hex. */
    fun nonceOf(hex: String): ByteArray? = bytesOfHex(hex)?.takeIf { it.size == NONCE_BYTES }
}

/** Finding the files a text references (garbage collection, access, moves, export). */
object FileReferences {
    private val REFERENCE = Regex("hiki:file/([0-9a-f]{32})(?![0-9a-f])")

    /** Every `hiki:file/<id>` in [text], in order of first appearance. */
    fun idsIn(text: String): Set<FileId> {
        if (!text.contains(HikiFileUrl.PREFIX)) return emptySet()
        return REFERENCE.findAll(text).mapTo(LinkedHashSet()) { FileId(it.groupValues[1]) }
    }

    /** True if [text] references [id]. */
    fun references(text: String, id: FileId): Boolean = id in idsIn(text)
}
