package io.hiki.core.files

import io.hiki.core.markdown.CodeHighlighting

/** The Files page's type filter (docs/ui-files.md). */
enum class FileGroup { Documents, Images, Other }

/** What a file is by its ending: its icon, its word and its [group]. Only a hint; nothing trusts it. */
enum class FileType(val label: String, val group: FileGroup) {
    Pdf("PDF", FileGroup.Documents),
    Document("Document", FileGroup.Documents),
    Spreadsheet("Spreadsheet", FileGroup.Documents),
    Presentation("Presentation", FileGroup.Documents),
    Text("Text", FileGroup.Documents),
    Code("Code", FileGroup.Other),
    Image("Image", FileGroup.Images),
    Archive("Archive", FileGroup.Other),
    Audio("Audio", FileGroup.Other),
    Video("Video", FileGroup.Other),
    Model("3D model", FileGroup.Other),
    Other("File", FileGroup.Other),
    ;

    companion object {
        private val BY_ENDING: Map<String, FileType> = buildMap {
            fun add(type: FileType, endings: String) = endings.split(' ').forEach { put(it, type) }
            add(Pdf, "pdf")
            add(Document, "doc docx odt rtf pages epub")
            add(Spreadsheet, "xls xlsx ods csv tsv numbers")
            add(Presentation, "ppt pptx odp key")
            add(Text, "txt md markdown log")
            add(
                Code,
                "gpx kml json jsonc json5 geojson xml yaml yml toml ini cfg conf properties env html htm css scss less vue js jsx mjs cjs ts tsx " +
                    "py kt kts java rs go c h cc cpp cxx hpp cs rb php swift sh bash zsh fish bat ps1 sql tex bib r lua pl diff patch gradle ipynb",
            )
            add(Image, "png jpg jpeg gif webp svg bmp tif tiff heic heif avif ico psd")
            add(Archive, "zip gz tgz tar 7z rar xz bz2 zst")
            add(Audio, "mp3 wav m4a flac ogg opus aac mid")
            add(Video, "mp4 mov webm mkv avi m4v")
            add(Model, "stl step stp 3mf obj iges igs fcstd scad gltf glb blend")
        }

        /** Names without an ending that are text. */
        private val TEXT_NAMES = setOf("makefile", "dockerfile", "readme", "license", "licence", "changelog", ".gitignore", ".editorconfig", ".env")

        fun of(name: String): FileType {
            val ending = FileNames.endingOf(name).lowercase()
            return BY_ENDING[ending] ?: if (name.lowercase() in TEXT_NAMES) Text else Other
        }
    }
}

/** What [FilePreview.of] made of a file's bytes. */
sealed interface FilePreview {
    /** Text to show, in [language] ([CodeHighlighting]'s name; null: plain). [endsEarly]: only the start of it. */
    data class Text(val text: String, val language: String?, val endsEarly: Boolean) : FilePreview

    /** Not text: the file is offered for download only. */
    data object None : FilePreview

    companion object {
        /** Bigger files are only offered for download. */
        const val MAX_BYTES: Long = 2_000_000

        /** Whether a preview is worth loading the bytes for: small enough, and not a type that is never text. */
        fun mayHave(name: String, byteSize: Long): Boolean = byteSize in 1..MAX_BYTES && when (FileType.of(name)) {
            FileType.Text, FileType.Code, FileType.Other -> true
            FileType.Spreadsheet -> FileNames.endingOf(name).lowercase() in setOf("csv", "tsv")
            FileType.Image -> FileNames.endingOf(name).equals("svg", ignoreCase = true)
            else -> false
        }

        /**
         * The preview of [bytes]: strict UTF-8 (a byte order mark dropped, line ends made `\n`) without control
         * characters text never has; anything else is [None]. At most [maxCharacters] are kept (whole lines).
         */
        fun of(name: String, bytes: ByteArray, maxCharacters: Int = Int.MAX_VALUE): FilePreview {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES) return None
            val decoded = try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (notText: CharacterCodingException) {
                return None
            }
            val text = decoded.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
            if (text.any { it < ' ' && it != '\n' && it != '\t' && it != '\u000C' && it != '\u001B' }) return None
            if (text.length <= maxCharacters) return Text(text, languageOf(name), endsEarly = false)
            val lineEnd = text.lastIndexOf('\n', maxCharacters)
            return Text(text.substring(0, if (lineEnd > 0) lineEnd else maxCharacters), languageOf(name), endsEarly = true)
        }

        /** The language to highlight [name] in, or null for plain text. */
        fun languageOf(name: String): String? {
            val ending = FileNames.endingOf(name).lowercase()
            val language = when (ending) {
                "gpx", "kml" -> "xml"
                "geojson", "ipynb" -> "json"
                "gradle" -> "kotlin"
                "tex", "bib" -> "latex"
                else -> ending
            }
            return language.takeIf { it.isNotEmpty() && CodeHighlighting.isSupported(it) }
        }
    }
}
