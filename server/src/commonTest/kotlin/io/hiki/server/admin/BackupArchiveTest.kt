package io.hiki.server.admin

import io.hiki.server.admin.backups.BackupRefusedException
import io.hiki.server.admin.backups.StreamingSha256
import io.hiki.server.admin.backups.Tar
import io.hiki.server.admin.backups.extractTar
import io.hiki.server.admin.backups.hexOf
import io.hiki.server.admin.backups.tarBytes
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.hiki.server.freshDataDirectory
import kotlinx.io.Buffer
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The backup archive's reader and writer (A33): round trips, and every kind of archive a backup must never be. */
class BackupArchiveTest {
    private val workspaceId = "01933b6e-0000-7000-8000-000000000001"

    @Test
    fun streamingSha256MatchesThePlatformHash() {
        val random = Random(8)
        for (size in listOf(0, 1, 55, 56, 63, 64, 65, 127, 128, 1000, 70_000)) {
            val bytes = random.nextBytes(size)
            val streaming = StreamingSha256()
            var offset = 0
            while (offset < size) {
                val chunk = minOf(size - offset, random.nextInt(1, 300))
                streaming.update(bytes, offset, chunk)
                offset += chunk
            }
            assertEquals(sha256(bytes).toHex(), hexOf(streaming.digest()), "size $size")
        }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hexOf(StreamingSha256().apply { update("abc".encodeToByteArray()) }.digest()))
    }

    @Test
    fun anArchiveRoundTrips() {
        val files = listOf(
            "manifest.json" to "{}".encodeToByteArray(),
            "accounts.db" to Random(1).nextBytes(1500),
            "workspaces/$workspaceId.db" to Random(2).nextBytes(512),
            "workspaces/$workspaceId.icon.png" to Random(3).nextBytes(10),
        )
        val archive = tarBytes(files)
        assertEquals(Tar.archiveSize(files.map { it.second.size.toLong() }), archive.size.toLong())
        val directory = Path(freshDataDirectory(), "extracted")
        val extracted = extractTar(Buffer().apply { write(archive) }, directory, 1_000_000)
        assertEquals(files.map { it.first }, extracted.map { it.name })
        for ((name, bytes) in files) {
            assertEquals(bytes.toList(), SystemFileSystem.source(Path(directory, name)).buffered().use { it.readByteArray() }.toList(), name)
            assertEquals(sha256(bytes).toHex(), extracted.first { it.name == name }.sha256)
        }
    }

    private fun refused(archive: ByteArray, limit: Long = 1_000_000): String {
        val directory = Path(freshDataDirectory(), "extracted")
        val failure = assertFailsWith<BackupRefusedException> { extractTar(Buffer().apply { write(archive) }, directory, limit) }
        return failure.message.orEmpty()
    }

    /** A header with any name, type flag and size field (what a hostile tool could write), checksum fixed up. */
    private fun rawHeader(name: String, type: Char = '0', size: Long = 0, magic: String = "ustar\u0000", sizeField: ByteArray? = null): ByteArray {
        val header = ByteArray(512)
        name.encodeToByteArray().copyInto(header, 0)
        "0000600".encodeToByteArray().copyInto(header, 100)
        (sizeField ?: (size.toString(8).padStart(11, '0') + "\u0000").encodeToByteArray()).copyInto(header, 124)
        "00000000000".encodeToByteArray().copyInto(header, 136)
        header[156] = type.code.toByte()
        magic.encodeToByteArray().copyInto(header, 257)
        "00".encodeToByteArray().copyInto(header, 263)
        "        ".encodeToByteArray().copyInto(header, 148)
        val checksum = header.sumOf { it.toInt() and 0xff }
        (checksum.toString(8).padStart(6, '0') + "\u0000 ").encodeToByteArray().copyInto(header, 148)
        return header
    }

    private fun archiveOf(vararg entries: Pair<ByteArray, ByteArray>): ByteArray {
        val buffer = Buffer()
        for ((header, data) in entries) {
            buffer.write(header)
            buffer.write(data)
            buffer.write(ByteArray(Tar.padding(data.size.toLong())))
        }
        buffer.write(Tar.END)
        return buffer.readByteArray()
    }

    @Test
    fun pathTraversalAbsolutePathsAndUnknownNamesAreRefused() {
        for (name in listOf("../evil", "workspaces/../../evil.db", "/etc/passwd", "workspaces/not-a-uuid.db", "workspaces/$workspaceId.db/x", "notes.txt", "workspaces\\$workspaceId.db", "./../evil")) {
            val message = refused(archiveOf(rawHeader(name, size = 3) to "abc".encodeToByteArray()))
            assertTrue("doesn’t" in message || "doesn't" in message || "accept" in message, "$name: $message")
        }
        val outside = Path(freshDataDirectory())
        assertFalse(SystemFileSystem.exists(Path(outside, "evil")))
    }

    @Test
    fun linksDevicesAndExtensionHeadersAreRefused() {
        assertTrue("link" in refused(archiveOf(rawHeader("accounts.db", type = '2') to ByteArray(0))))
        assertTrue("link" in refused(archiveOf(rawHeader("accounts.db", type = '1') to ByteArray(0))))
        for (type in listOf('3', '4', '6', 'x', 'g', 'L', 'K')) {
            assertTrue("files only" in refused(archiveOf(rawHeader("accounts.db", type = type) to ByteArray(0))), "type $type")
        }
        assertTrue("folder" in refused(archiveOf(rawHeader("secrets/", type = '5') to ByteArray(0))))
        // A directory entry for workspaces/ itself is harmless (GNU tar writes one).
        val directory = Path(freshDataDirectory(), "extracted")
        extractTar(Buffer().apply { write(archiveOf(rawHeader("workspaces/", type = '5') to ByteArray(0))) }, directory, 1000)
    }

    @Test
    fun damagedOversizedAndDuplicateArchivesAreRefused() {
        val good = archiveOf(rawHeader("accounts.db", size = 3) to "abc".encodeToByteArray())
        val badChecksum = good.copyOf().also { it[10] = 'x'.code.toByte() }
        assertTrue("checksum" in refused(badChecksum))
        assertTrue("ends early" in refused(good.copyOf(700)))
        assertTrue("ends early" in refused(good.copyOf(512 + 1)))
        assertTrue("larger" in refused(archiveOf(rawHeader("accounts.db", size = 3) to "abc".encodeToByteArray()), limit = 2))
        assertTrue("larger" in refused(archiveOf(rawHeader("server-secret.key", size = 5000) to ByteArray(5000))))
        assertTrue("twice" in refused(archiveOf(rawHeader("accounts.db", size = 1) to "a".encodeToByteArray(), rawHeader("accounts.db", size = 1) to "b".encodeToByteArray())))
        // Base-256 sizes (GNU) aren't read: the size can't be checked.
        val base256 = ByteArray(12).also { it[0] = 0x80.toByte(); it[11] = 3 }
        assertTrue("size" in refused(archiveOf(rawHeader("accounts.db", sizeField = base256) to "abc".encodeToByteArray())))
        assertTrue("can read" in refused(archiveOf(rawHeader("accounts.db", size = 3, magic = "pkzip!") to "abc".encodeToByteArray())))
        assertTrue("ends early" in refused(ByteArray(0)))
    }
}
