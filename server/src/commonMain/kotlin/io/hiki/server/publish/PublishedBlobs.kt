package io.hiki.server.publish

import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/**
 * The published sites' files on disk (docs/publish.md §2.2): `<data>/published/<first two hex>/<sha-256>`, one file per
 * content, shared by every version and site that uses it (rows in `published_files` count the references). Written
 * once, atomically (a temporary name, then a move), never changed. The bundle each version came from is kept in
 * `accounts.db`, so lost files can be generated again.
 */
internal class PublishedBlobs(dataDirectory: String) {
    private val root = Path(dataDirectory, DIRECTORY)

    fun hashOf(bytes: ByteArray): String = sha256(bytes).toHex()

    private fun pathOf(hash: String): Path {
        require(hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) { "a blob hash is 64 lowercase hex digits" }
        return Path(root, hash.take(2), hash)
    }

    /** Stores [bytes] (if not there yet) and answers their hash. */
    fun put(bytes: ByteArray): String {
        val hash = hashOf(bytes)
        val path = pathOf(hash)
        if (SystemFileSystem.exists(path)) return hash
        val directory = Path(root, hash.take(2))
        if (!SystemFileSystem.exists(directory)) SystemFileSystem.createDirectories(directory)
        val temporary = Path(directory, "$hash.tmp")
        SystemFileSystem.sink(temporary).buffered().use { it.write(bytes) }
        SystemFileSystem.atomicMove(temporary, path)
        return hash
    }

    fun get(hash: String): ByteArray? {
        val path = pathOf(hash)
        if (!SystemFileSystem.exists(path)) return null
        return SystemFileSystem.source(path).buffered().use { it.readByteArray() }
    }

    fun exists(hash: String): Boolean = SystemFileSystem.exists(pathOf(hash))

    fun delete(hash: String) {
        val path = pathOf(hash)
        if (SystemFileSystem.exists(path)) SystemFileSystem.delete(path)
    }

    companion object {
        const val DIRECTORY: String = "published"
    }
}
