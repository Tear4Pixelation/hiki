package io.hiki.server.admin.backups

import io.hiki.core.model.isValidUuid
import io.hiki.server.restrictToOwner
import kotlinx.io.Buffer
import kotlinx.io.Source
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/**
 * The backup archive (A33): a POSIX **ustar** file of the backup directory, written and read here (no dependency; the
 * user asked for a small, careful reader and writer). Only regular files, owner-only mode, names from [BackupNames].
 */
internal object Tar {
    const val BLOCK: Int = 512

    /** The 512-byte ustar header of a regular file [name] (≤ 100 ASCII characters) of [size] bytes. */
    fun header(name: String, size: Long, modifiedSeconds: Long): ByteArray {
        require(name.length in 1..100 && name.all { it.code in 0x21..0x7e }) { "tar name $name" }
        require(size >= 0 && size < 8L * 1024 * 1024 * 1024) { "tar size $size" }
        val header = ByteArray(BLOCK)
        fun put(offset: Int, value: String) = value.encodeToByteArray().copyInto(header, offset)
        fun octal(offset: Int, width: Int, value: Long) = put(offset, value.toString(8).padStart(width - 1, '0'))
        put(0, name)
        octal(100, 8, 0b110_000_000) // 0600
        octal(108, 8, 0)
        octal(116, 8, 0)
        octal(124, 12, size)
        octal(136, 12, modifiedSeconds.coerceAtLeast(0))
        put(148, "        ")
        header[156] = '0'.code.toByte()
        put(257, "ustar")
        header[262] = 0
        put(263, "00")
        put(265, "hiki")
        put(297, "hiki")
        val checksum = header.sumOf { it.toInt() and 0xff }
        put(148, checksum.toString(8).padStart(6, '0'))
        header[154] = 0
        header[155] = ' '.code.toByte()
        return header
    }

    /** Zero bytes after [size] bytes of data up to the next block. */
    fun padding(size: Long): Int = ((BLOCK - (size % BLOCK)) % BLOCK).toInt()

    /** The end of an archive: two zero blocks. */
    val END: ByteArray = ByteArray(2 * BLOCK)

    /** The archive's size for files of [sizes]: a header and padded data each, then [END]. */
    fun archiveSize(sizes: List<Long>): Long = sizes.sumOf { BLOCK + it + padding(it) } + END.size
}

/** The only names a backup holds (A33): anything else in an archive is refused, so no path can leave its directory. */
internal object BackupNames {
    const val MANIFEST = "manifest.json"
    const val ACCOUNTS = "accounts.db"
    const val SERVER_ICON = "server-icon.png"
    const val SERVER_KEY = "server-secret.key"
    const val WORKSPACES = "workspaces"

    /** The published sites' blobs (docs/publish.md §10): `published/<first two hex>/<sha-256>`, as on disk. */
    const val PUBLISHED = "published"

    fun workspace(workspaceId: String): String = "$WORKSPACES/$workspaceId.db"

    fun workspaceIcon(workspaceId: String): String = "$WORKSPACES/$workspaceId.icon.png"

    fun published(hash: String): String = "$PUBLISHED/${hash.take(2)}/$hash"

    /** The hash of a `published/<two hex>/<sha-256>` name (64 lowercase hex digits, the first two its folder), or null. */
    fun publishedHashOf(name: String): String? {
        val parts = name.split('/')
        if (parts.size != 3 || parts[0] != PUBLISHED) return null
        val hash = parts[2]
        return hash.takeIf { isBlobHash(it) && parts[1] == it.take(2) }
    }

    fun isBlobHash(hash: String): Boolean = hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }

    /** A folder an archive may name (it creates nothing): `workspaces/`, `published/` and `published/<two hex>/`. */
    fun isAllowedFolder(name: String): Boolean {
        val folder = name.trimEnd('/')
        if (folder in setOf("", ".", WORKSPACES, PUBLISHED)) return true
        val shard = folder.removePrefix("$PUBLISHED/")
        return shard != folder && shard.length == 2 && shard.all { it in '0'..'9' || it in 'a'..'f' }
    }

    /** True for the names above (workspace ids must be UUIDs, blob names hashes: no `..`, no separators, no absolute paths). */
    fun isAllowed(name: String): Boolean = when {
        name == MANIFEST || name == ACCOUNTS || name == SERVER_ICON || name == SERVER_KEY -> true
        publishedHashOf(name) != null -> true
        name.startsWith("$WORKSPACES/") -> {
            val file = name.removePrefix("$WORKSPACES/")
            (file.endsWith(".icon.png") && isValidUuid(file.removeSuffix(".icon.png"))) || (file.endsWith(".db") && isValidUuid(file.removeSuffix(".db")))
        }
        else -> false
    }

    /** The workspace id of a `workspaces/<id>.db` name, or null. */
    fun workspaceIdOf(name: String): String? =
        name.takeIf { it.startsWith("$WORKSPACES/") && it.endsWith(".db") }?.removePrefix("$WORKSPACES/")?.removeSuffix(".db")?.takeIf(::isValidUuid)

    /** The most a file of [name] may hold in an archive. */
    fun maxBytes(name: String, archiveLimit: Long): Long = when {
        name == MANIFEST -> MAX_MANIFEST_BYTES
        name == SERVER_KEY -> 4 * 1024
        name.endsWith(".png") -> 2L * 1024 * 1024
        else -> archiveLimit
    }
}

/** An archive that isn't a Hiki backup, or is damaged: [message] is what the panel shows (no paths, no bytes). */
internal class BackupRefusedException(message: String) : Exception(message)

/** One file read from an archive: its [name], size and SHA-256 (lowercase hex). */
internal class ExtractedFile(val name: String, val bytes: Long, val sha256: String)

/**
 * Reads the ustar archive [source] into [directory] (created owner-only; must be new), file by file, refusing anything a
 * backup can't hold before writing a byte of it:
 *
 * - **regular files only**: links (`1`, `2`), devices, FIFOs, pax (`x`, `g`) and GNU (`L`, `K`) extension headers are
 *   refused; directory entries (`5`) are accepted only for `workspaces/`, `published/` and its two-hex folders (`./`
 *   too) and create nothing;
 * - **names** only from [BackupNames] (a leading `./` is dropped), each at most once: no absolute path, no `..`, no
 *   separator in a workspace id;
 * - **sizes**: octal only (no base-256), at most [BackupNames.maxBytes] per file and [archiveLimit] in all, at most
 *   [MAX_ENTRIES] entries;
 * - **headers**: the checksum and the `ustar` magic are checked.
 *
 * Throws [BackupRefusedException]; a partial [directory] is left for the caller to delete.
 */
internal fun extractTar(source: Source, directory: Path, archiveLimit: Long): List<ExtractedFile> {
    if (SystemFileSystem.exists(directory)) throw IllegalStateException("$directory exists")
    SystemFileSystem.createDirectories(directory)
    restrictToOwner(directory.toString(), isDirectory = true)
    val files = ArrayList<ExtractedFile>()
    val seen = HashSet<String>()
    var total = 0L
    var entries = 0
    val chunk = ByteArray(64 * 1024)
    while (true) {
        val header = source.readBlockOrNull() ?: throw BackupRefusedException("The archive ends early. It may be incomplete.")
        if (header.all { it == 0.toByte() }) break
        if (++entries > MAX_ENTRIES) throw BackupRefusedException("The archive has too many files to be a Hiki backup.")
        val checksum = parseOctal(header, 148, 8) ?: throw BackupRefusedException("The archive is damaged (a header can't be read).")
        val actual = header.withIndex().sumOf { (index, byte) -> if (index in 148 until 156) 32 else byte.toInt() and 0xff }
        if (checksum != actual.toLong()) throw BackupRefusedException("The archive is damaged (a header's checksum is wrong).")
        val magic = header.copyOfRange(257, 263).decodeToString()
        if (magic != "ustar\u0000" && magic != "ustar ") throw BackupRefusedException("This isn't a .tar archive Hiki can read.")
        val size = parseOctal(header, 124, 12) ?: throw BackupRefusedException("The archive is damaged (a size can't be read).")
        val rawName = nameOf(header) ?: throw BackupRefusedException("The archive holds a file name Hiki doesn't accept.")
        val name = rawName.removePrefix("./")
        when (header[156].toInt().toChar()) {
            '0', '\u0000' -> Unit
            '5' -> {
                if (!BackupNames.isAllowedFolder(name) || size != 0L) {
                    throw BackupRefusedException("The archive holds a folder a Hiki backup doesn't have.")
                }
                continue
            }
            '1', '2' -> throw BackupRefusedException("The archive holds a link. Hiki backups hold files only.")
            else -> throw BackupRefusedException("The archive holds something other than files. Hiki backups hold files only.")
        }
        if (!BackupNames.isAllowed(name)) throw BackupRefusedException("The archive holds a file a Hiki backup doesn't have.")
        if (!seen.add(name)) throw BackupRefusedException("The archive holds the same file twice.")
        if (size > BackupNames.maxBytes(name, archiveLimit)) throw BackupRefusedException("A file in the archive is larger than a backup's file can be.")
        total += size
        if (total > archiveLimit) throw BackupRefusedException("The archive is larger than this server accepts.")
        val target = Path(directory, name)
        target.parent?.let { parent ->
            if (!SystemFileSystem.exists(parent)) {
                SystemFileSystem.createDirectories(parent)
                restrictToOwner(parent.toString(), isDirectory = true)
            }
        }
        val hash = StreamingSha256()
        SystemFileSystem.sink(target).buffered().use { sink ->
            var left = size
            while (left > 0) {
                val wanted = minOf(left, chunk.size.toLong()).toInt()
                val read = source.readAtMostTo(chunk, 0, wanted)
                if (read <= 0) throw BackupRefusedException("The archive ends early. It may be incomplete.")
                sink.write(chunk, 0, read)
                hash.update(chunk, 0, read)
                left -= read
            }
        }
        restrictToOwner(target.toString(), isDirectory = false)
        source.skipFully(Tar.padding(size).toLong())
        files += ExtractedFile(name, size, hexOf(hash.digest()))
    }
    return files
}

/** Archives above this many entries are refused (a backup has 2 per workspace, 4 more, and one per published blob). */
internal const val MAX_ENTRIES: Int = 100_000

/** The largest `manifest.json` read (about 250 bytes per entry, so [MAX_ENTRIES] fit). */
internal const val MAX_MANIFEST_BYTES: Long = 32L * 1024 * 1024

private fun Source.readBlockOrNull(): ByteArray? {
    val block = ByteArray(Tar.BLOCK)
    var filled = 0
    while (filled < Tar.BLOCK) {
        val read = readAtMostTo(block, filled, Tar.BLOCK)
        if (read <= 0) return if (filled == 0) null else throw BackupRefusedException("The archive ends early. It may be incomplete.")
        filled += read
    }
    return block
}

private fun Source.skipFully(count: Long) {
    var left = count
    val scratch = ByteArray(Tar.BLOCK)
    while (left > 0) {
        val read = readAtMostTo(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
        if (read <= 0) throw BackupRefusedException("The archive ends early. It may be incomplete.")
        left -= read
    }
}

/** An octal field (NUL- or space-terminated, optional leading spaces); null for base-256 or anything else. */
private fun parseOctal(header: ByteArray, offset: Int, width: Int): Long? {
    val field = header.copyOfRange(offset, offset + width)
    if (field[0].toInt() and 0x80 != 0) return null
    val digits = field.map { it.toInt().toChar() }.dropWhile { it == ' ' }.takeWhile { it != '\u0000' && it != ' ' }
    if (digits.isEmpty() || digits.size > 11 || digits.any { it !in '0'..'7' }) return null
    return digits.fold(0L) { value, digit -> value * 8 + (digit - '0') }
}

/** The entry's name (ustar prefix + name), printable ASCII only, or null. */
private fun nameOf(header: ByteArray): String? {
    fun field(offset: Int, width: Int): String? {
        val bytes = header.copyOfRange(offset, offset + width).takeWhile { it != 0.toByte() }
        if (bytes.any { it.toInt() !in 0x20..0x7e }) return null
        return bytes.toByteArray().decodeToString()
    }
    val name = field(0, 100) ?: return null
    val prefix = field(345, 155) ?: return null
    val full = if (prefix.isEmpty()) name else "$prefix/$name"
    return full.takeIf { it.isNotEmpty() && !it.startsWith("/") && "\\" !in it }
}

/** A tar archive in memory (tests and small files): [files] by name, in order. */
internal fun tarBytes(files: List<Pair<String, ByteArray>>, modifiedSeconds: Long = 0): ByteArray {
    val buffer = Buffer()
    for ((name, bytes) in files) {
        buffer.write(Tar.header(name, bytes.size.toLong(), modifiedSeconds))
        buffer.write(bytes)
        buffer.write(ByteArray(Tar.padding(bytes.size.toLong())))
    }
    buffer.write(Tar.END)
    return buffer.readByteArray()
}
