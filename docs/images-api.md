# Images in pages: the app-facing seam

> Status: **seam fixed 2026-11-26** for the UI agent; design and reasons in [images.md](images.md). Code:
> `core/src/commonMain/kotlin/io/hiki/core/files/` (ids, formats, checks, wire types),
> `core/.../markdown/ImageMarkdown.kt` (the block), `storage/src/commonMain/kotlin/io/hiki/storage/files/` (the client
> cache, uploads and downloads), `server/.../files/` (routes, store, collector). KDoc is the reference; this page is
> the map. Files of any type use the same routes and cache: [files.md](files.md) §6, §8. Signatures below are the contract: the backend keeps them; ask before changing one.

## 1. The block (core, `io.hiki.core.markdown`)

```kotlin
enum class BlockKind { …, Image("![") }          // BlockSyntax.of(text).kind == BlockKind.Image for an image block

data class ImageBlock(
    val alt: String,
    val target: ImageTarget,
    val title: String? = null,
    /** Height in dp (the width follows the ratio, scaled down to the column); null = natural size, capped to the column. */
    val height: Int? = null,
    /** Every other `{…}` attribute, verbatim and in order (`.class`, `#id`, `key=value`). */
    val otherAttributes: List<String> = emptyList(),
)

sealed interface ImageTarget {
    data class File(val id: FileId) : ImageTarget        // hiki:file/<id>
    data class External(val url: String) : ImageTarget   // http(s): never loaded (images.md §8)
    data class Other(val raw: String) : ImageTarget      // anything else (relative path, data:, file:): placeholder
}

object ImageMarkdown {
    fun parse(text: String): ImageBlock?                 // null: not an image block
    fun format(image: ImageBlock): String                // canonical Markdown
    fun of(fileId: FileId, alt: String = "", height: Int? = null): String
    fun withHeight(text: String, height: Int?): String?  // null if text isn't an image block
    fun withAlt(text: String, alt: String): String?
}
```

The editor treats `BlockKind.Image` as atomic (like `Table`): resize → `block.edit` with `withHeight`; alt text →
`withAlt`; replace → a new insert's Markdown.

## 2. Ids, formats, checks (core, `io.hiki.core.files`)

```kotlin
@JvmInline value class FileId(val value: String)         // 32 lowercase hex; FileId.isValid(text)
object HikiFileUrl { const val PREFIX = "hiki:file/"; fun of(id: FileId): String; fun parse(target: String): FileId? }
object FileIds { fun newNonce(): ByteArray; fun derive(nonce: ByteArray, bytes: ByteArray): FileId }
object FileReferences { fun idsIn(text: String): Set<FileId> }

enum class ImageFormat(val mimeType: String, val extension: String) { Png, Jpeg, Gif, WebP, Avif, Bmp, Svg }
data class ImageInfo(val format: ImageFormat, val width: Int, val height: Int, val animated: Boolean)
object ImageSniffer { fun sniff(bytes: ByteArray): ImageInfo? }     // header only, never decodes

object ImageRules {
    const val MAX_UPLOAD_BYTES: Long = 10_000_000
    const val MAX_DIMENSION: Int = 16_384
    const val MAX_PIXELS: Long = 64_000_000
    val THUMBNAIL_WIDTHS: List<Int>                       // 320, 640, 1280, 2560
    fun check(bytes: ByteArray): ImageCheck
    fun variantWidthsFor(info: ImageInfo): List<Int>      // which variants to make at insert ([] for SVG/animated)
    fun variantWidthFor(displayWidthPx: Int, originalWidth: Int): Int?  // null = the original
}

sealed interface ImageCheck {
    data class Ok(val info: ImageInfo) : ImageCheck
    /** Over 10 MB: offer the downscale dialog (raster only; an SVG or animation can't be downscaled → refuse). */
    data class TooLarge(val bytes: Long, val info: ImageInfo?) : ImageCheck
    data class TooManyPixels(val info: ImageInfo) : ImageCheck
    data object Unsupported : ImageCheck
    data class UnsafeSvg(val reason: String) : ImageCheck  // reason is for logs, not the user
}
```

## 3. What the UI calls: `PageFiles` (storage, `io.hiki.storage.files`)

One per open workspace (next to its `HikiStore`). Implemented by `ClientFiles`.

```kotlin
interface PageFiles {
    /** Checks picked, pasted or dropped bytes (sniff, size, pixels, SVG safety). Cheap; no decoding. */
    fun check(bytes: ByteArray): ImageCheck

    /**
     * Keeps [original] (already checked Ok; after the downscale dialog, the downscaled bytes) and the [variants] the
     * UI made with [ImageCodec.makeVariants] on this device, queues their upload and returns the Markdown to write as
     * the new block's text (`ImageMarkdown.of(id, alt)`). Works offline. [pageId]: the page the block goes into.
     */
    suspend fun insert(pageId: PageId, original: ByteArray, info: ImageInfo, variants: List<ImageVariant>, alt: String = ""): InsertedImage

    /**
     * The bytes to draw for [fileId] on [pageId] at [displayWidthPx] (device pixels): the best cached or downloaded
     * variant, else the original. [ImageLoad.Ready.variantWidth] null = the original.
     */
    suspend fun load(pageId: PageId, fileId: FileId, displayWidthPx: Int): ImageLoad

    /** The original (export, "Open", copy to another workspace). */
    suspend fun original(pageId: PageId, fileId: FileId): ImageLoad

    /** Keeps a variant this device made for viewing a file that had none (never uploaded). */
    suspend fun keepLocalVariant(fileId: FileId, variant: ImageVariant)

    /** Upload state per file this device inserted; files not listed are uploaded (or not this device's). */
    val uploads: StateFlow<Map<FileId, UploadState>>

    /** Retries failed and waiting uploads now ("Try again"). */
    suspend fun retryUploads()

    /** Drops a failed upload (the user removed the block). */
    suspend fun discard(fileId: FileId)
}

data class ImageVariant(val width: Int, val height: Int, val format: ImageFormat, val bytes: ByteArray)
data class InsertedImage(val fileId: FileId, val markdown: String)

sealed interface ImageLoad {
    data class Ready(val bytes: ByteArray, val info: ImageInfo, val variantWidth: Int?) : ImageLoad
    /**
     * Referenced but not on the server yet (another device's upload in flight): "X is uploading this image" with
     * [uploaderUserId] (null: unknown), placeholder in [width] × [height] when known (0 otherwise); [stalled] after 24 h
     * ("Upload didn't finish", Remove). Retried on the next feed nudge.
     */
    data class Pending(val uploaderUserId: String?, val width: Int, val height: Int, val stalled: Boolean) : ImageLoad
    data object Offline : ImageLoad            // "Not available offline"
    data object NotFound : ImageLoad           // no access, deleted, or not a picture
}

enum class UploadState { Waiting, Uploading, WorkspaceFull, Failed }
```

## 4. What the UI implements: `ImageCodec` (per platform, app module)

The backend never decodes. The UI agent provides this (Skia on desktop and web, `ImageDecoder`/`Bitmap` on Android):

```kotlin
interface ImageCodec {
    /** Variants for [ImageRules.variantWidthsFor] (WebP where the platform encodes it, else JPEG/PNG). */
    suspend fun makeVariants(bytes: ByteArray, info: ImageInfo, widths: List<Int>): List<ImageVariant>
    /** The downscale dialog: the largest re-encoding of [bytes] that fits [maxBytes], or null if impossible. */
    suspend fun downscaleToFit(bytes: ByteArray, info: ImageInfo, maxBytes: Long): ByteArray?
    /** Export to PDF: decoded pixels. */
    suspend fun decode(bytes: ByteArray, info: ImageInfo, maxWidth: Int): io.hiki.core.export.RasterImage?
}
```

Mockup decisions (2026-11-26): `downscaleToFit` writes JPEG at quality 90; PNG and WebP keep their format. The size
is the **height** (corrected 2026-11-27), stored as `{height=N}` in dp; the width follows from the aspect ratio, and an
image that would be wider than the column scales down to fit, ratio kept; "Reset size" is
`ImageMarkdown.withHeight(text, null)` (removes the attribute: natural size, capped to the column).

Flow for paste/drop/`/image`: `check` → (`TooLarge` → dialog → `downscaleToFit` → `check` again) → `makeVariants` →
`insert` → write the block. Viewing: `load` → if `variantWidth == null` and the original is wider than needed, make
the variant with `makeVariants` and `keepLocalVariant` it.

## 5. Export (core, `io.hiki.core.export`)

```kotlin
PageExport.imageSources(page: ExportPage): Set<FileId>
data class ExportImage(val bytes: ByteArray, val info: ImageInfo, val pixels: RasterImage? = null)  // pixels: PDF only, not needed for JPEG
ExportInput(…, images: Map<FileId, ExportImage> = emptyMap())
```

## 6. Wire (server routes)

All under `/api/v1/w/{workspaceId}`, authenticated, link sessions allowed. Errors `{"error": code}`.

| Route | Who | Answer |
|---|---|---|
| `PUT /files/{id}?page={pageId}` header `Hiki-File-Nonce: <32 hex>`, body = the bytes | Edit on the page | 201 `FileInfo` (200 when it already existed); 400 `fileIdMismatch`; 410 `fileDeleted`; 413 `fileTooLarge` / `quotaExceeded`; 404 page hidden; (since files.md any type up to 20 MB is stored: what isn't a safe image is never served as one); 403 `readOnly` |
| `GET /files/{id}?page={pageId}[&width=640]` | View on the page and the page references the file (or the uploader, 24 h) | the bytes; `Content-Type` from the sniffed format; `Hiki-Variant-Width: 640` (absent: the original); `Cache-Control: private, max-age=31536000, immutable`; 404 otherwise |
| `GET /files/{id}/info?page={pageId}` | as GET | `FileInfo`; for a referenced file without bytes `state` = `pending` (or `stalled` after 24 h) with `uploaderUserId` and `since` |
| `PUT /files/{id}/pending?page={pageId}` body `PendingFile` | Edit on the page | 204: the uploading device's declaration (before the bytes); ignored once the file is ready |
| `PUT /files/{id}/variants/{width}` body = PNG/JPEG/WebP | the original's uploader | 201; 409 `variantExists`; 422 `variantInvalid`; 413 `quotaExceeded`; 404 |

```kotlin
@Serializable data class FileInfo(val id: String, val state: String /* ready, pending, stalled */, val mimeType: String,
    val width: Int, val height: Int, val byteSize: Long, val nonce: String, val variants: List<Int>,
    val uploaderUserId: String?, val since: Long?)
@Serializable data class PendingFile(val mimeType: String, val width: Int, val height: Int, val byteSize: Long)
object FileErrors { FILE_ID_MISMATCH, FILE_TOO_LARGE, FILE_UNSUPPORTED_TYPE, FILE_TOO_MANY_PIXELS, FILE_UNSAFE_SVG,
    FILE_PENDING, VARIANT_EXISTS, VARIANT_INVALID }
```

## 7. TEMPORARY stubs for the UI agent

The real one is wired: **`SessionSync.files`** (`app/.../sync/SessionSync.kt`) is the workspace's `ClientFiles`
(null for a local-only session); it uploads after every sync cycle. For previews and screenshot tests the UI can use
`InMemoryPageFiles` (`storage/src/commonMain/kotlin/io/hiki/storage/files/InMemoryPageFiles.kt`, TEMPORARY): it keeps
everything in memory, uploads nothing, answers `load` from what was inserted, and takes a map of ids to
`ImageLoad.Pending` to preview the "X is uploading this image" placeholder.

The UI's part is built in `app/.../images/` (approved mockup Protiki/images/images.html): `ImageBlock` (renders
`ImageLoad` and this device's `uploads`, the height handle, the alt caption, the menu and keys), `ImageInsertion` and
`ImageDialogs` (check → downscale dialog → `makeVariants` → `insert`), `AppImageCodec` with the platform encoders
(`ImagePlatform.*.kt`: Skia on desktop and web, `Bitmap.compress` on Android; no SVG on Android), paste / drop /
`/image` (`AppSlashCommand.Image`, a placeholder shown and not written until a file fills it), the external-image
placeholder with Load, and the export wiring in `PageExporter`. The session hands `SessionSync.files` (a local-only
workspace: `ClientFiles` without a transport) to the editors as `PageImages`. The block's size is stored as
`{height=N}` (`ImageMarkdown.withHeight`, `ImageBlock.height`).
