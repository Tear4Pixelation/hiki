package io.hiki.storage.files

import io.hiki.core.files.FileApi
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileList
import io.hiki.core.files.FileNamesAnswer
import io.hiki.core.files.FileNamesRequest
import io.hiki.core.files.PendingFile
import io.hiki.core.files.RenameFile
import io.hiki.core.model.PageId
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.SyncErrorBody
import io.hiki.core.sync.SyncErrors
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncTransportException
import io.hiki.storage.bearerTokenOf
import io.hiki.storage.createSyncHttpClient
import io.hiki.storage.expectUser
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlin.time.Duration.Companion.seconds

/** What [FileTransport.download] got. */
sealed interface Download {
    /** [variantWidth] null: the original. */
    class Bytes(val bytes: ByteArray, val variantWidth: Int?) : Download

    /** A page names it, the bytes haven't arrived (see [FileTransport.info]). */
    data object Pending : Download

    data object NotFound : Download

    /** Someone deleted the file: its bytes are gone everywhere. */
    data object Deleted : Download
}

/** A refusal that retrying won't change ([FileErrors] codes, or `notFound`, `readOnly`). */
class FileRefusedException(val code: String) : Exception("The server refused the file: $code")

/**
 * The file routes from a client (docs/images-api.md §6, docs/files.md §6). A null page: Files, where the rights to the
 * file itself decide (never for link sessions). Errors: [SyncTransportException.Network] (retry later),
 * [SyncTransportException.QuotaExceeded] (full), [SyncTransportException.SessionEnded]/[SyncTransportException.Unauthorized],
 * [FileRefusedException] (refused for good).
 */
interface FileTransport {
    /** Uploads [bytes] as [id] (with its [nonce]) into page [pageId], called [name] (null: a picture without a name). */
    suspend fun upload(id: FileId, nonce: ByteArray, pageId: PageId?, bytes: ByteArray, name: String? = null): FileInfo

    /** The uploading device's declaration, before the bytes. */
    suspend fun declarePending(id: FileId, pageId: PageId, pending: PendingFile)

    /** Uploads a variant; false if the server had that width already (first write wins). */
    suspend fun uploadVariant(id: FileId, width: Int, bytes: ByteArray): Boolean

    /** The bytes to show at [width] pixels (null: the original). */
    suspend fun download(id: FileId, pageId: PageId?, width: Int?): Download

    /** The server's description (pending ones too), or null when the caller may not see it. */
    suspend fun info(id: FileId, pageId: PageId?): FileInfo?

    /** Every file the caller may see. */
    suspend fun list(): FileList

    /**
     * The descriptions of those of [ids] (at most [FileNamesRequest.MAX_IDS]) that page [pageId] references.
     * [SyncTransportException.Unauthorized] for a link session, which only has [info].
     */
    suspend fun names(pageId: PageId, ids: Collection<FileId>): List<FileInfo>

    suspend fun rename(id: FileId, name: String): FileEntry

    suspend fun keep(id: FileId): FileEntry

    suspend fun delete(id: FileId)
}

/**
 * [FileTransport] over HTTP, with the same credentials as the workspace's [io.hiki.storage.HttpSyncTransport].
 * [workspaceIdOf] names the workspace (`/api/v1/w/{id}/files`); a local-mode session learns it from its first sync, so
 * until then every call fails as [SyncTransportException.Network] (retried like being offline).
 */
class HttpFileTransport(
    baseUrl: String,
    private val credentials: SyncCredentials,
    private val workspaceIdOf: suspend () -> String?,
    private val httpClient: HttpClient = createSyncHttpClient(),
) : FileTransport {
    constructor(baseUrl: String, credentials: SyncCredentials, workspaceId: String, httpClient: HttpClient = createSyncHttpClient()) :
        this(baseUrl, credentials, { workspaceId }, httpClient)

    private val baseUrl = baseUrl.trimEnd('/')

    private suspend fun workspace(): String = workspaceIdOf() ?: throw SyncTransportException.Network("the workspace isn't known yet")

    override suspend fun upload(id: FileId, nonce: ByteArray, pageId: PageId?, bytes: ByteArray, name: String?): FileInfo {
        val workspaceId = workspace()
        val token = bearerTokenOf(credentials)
        val response = exchange {
            httpClient.put(baseUrl + FileApi.filePath(workspaceId, id)) {
                authenticate(token)
                onPage(pageId)
                header(FileApi.NONCE_HEADER, FileIds.nonceHex(nonce))
                if (!name.isNullOrEmpty()) header(FileApi.NAME_HEADER, FileApi.encodeName(name))
                contentType(ContentType.Application.OctetStream)
                timeout { requestTimeoutMillis = UPLOAD_TIMEOUT.inWholeMilliseconds }
                setBody(bytes)
            }
        }
        check(response, refusable = true)
        return decodeInfo(response)
    }

    override suspend fun declarePending(id: FileId, pageId: PageId, pending: PendingFile) {
        val workspaceId = workspace()
        val token = bearerTokenOf(credentials)
        val response = exchange {
            httpClient.put(baseUrl + FileApi.pendingPath(workspaceId, id)) {
                authenticate(token)
                parameter(FileApi.PAGE_PARAMETER, pageId.value)
                contentType(ContentType.Application.Json)
                setBody(HikiJson.client.encodeToString(PendingFile.serializer(), pending))
            }
        }
        check(response, refusable = true)
    }

    override suspend fun uploadVariant(id: FileId, width: Int, bytes: ByteArray): Boolean {
        val workspaceId = workspace()
        val token = bearerTokenOf(credentials)
        val response = exchange {
            httpClient.put(baseUrl + FileApi.variantPath(workspaceId, id, width)) {
                authenticate(token)
                contentType(ContentType.Application.OctetStream)
                timeout { requestTimeoutMillis = UPLOAD_TIMEOUT.inWholeMilliseconds }
                setBody(bytes)
            }
        }
        if (response.status == HttpStatusCode.Conflict) return false
        check(response, refusable = true)
        return true
    }

    override suspend fun download(id: FileId, pageId: PageId?, width: Int?): Download {
        val workspaceId = workspace()
        val token = bearerTokenOf(credentials)
        val response = exchange {
            httpClient.get(baseUrl + FileApi.filePath(workspaceId, id)) {
                authenticate(token)
                onPage(pageId)
                if (width != null) parameter(FileApi.WIDTH_PARAMETER, width.toString())
                timeout { requestTimeoutMillis = UPLOAD_TIMEOUT.inWholeMilliseconds }
            }
        }
        if (response.status == HttpStatusCode.NotFound) {
            return if (errorCode(response) == FileErrors.FILE_PENDING) Download.Pending else Download.NotFound
        }
        if (response.status == HttpStatusCode.Gone) return Download.Deleted
        check(response, refusable = false)
        val bytes = try {
            response.readRawBytes()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw SyncTransportException.Network(failure.message ?: "download failed", failure)
        }
        return Download.Bytes(bytes, response.headers[FileApi.VARIANT_WIDTH_HEADER]?.toIntOrNull())
    }

    override suspend fun info(id: FileId, pageId: PageId?): FileInfo? {
        val workspaceId = workspace()
        val token = bearerTokenOf(credentials)
        val response = exchange {
            httpClient.get(baseUrl + FileApi.infoPath(workspaceId, id)) {
                authenticate(token)
                onPage(pageId)
            }
        }
        if (response.status == HttpStatusCode.NotFound) return null
        check(response, refusable = false)
        return decodeInfo(response)
    }

    override suspend fun list(): FileList = answerOf(FileList.serializer(), request(HttpMethod.Get, FileApi.listPath(workspace())))

    override suspend fun names(pageId: PageId, ids: Collection<FileId>): List<FileInfo> {
        val body = HikiJson.client.encodeToString(FileNamesRequest.serializer(), FileNamesRequest(pageId.value, ids.map { it.value }))
        return answerOf(FileNamesAnswer.serializer(), request(HttpMethod.Post, FileApi.namesPath(workspace()), body)).files
    }

    override suspend fun rename(id: FileId, name: String): FileEntry {
        val body = HikiJson.client.encodeToString(RenameFile.serializer(), RenameFile(name))
        return answerOf(FileEntry.serializer(), request(HttpMethod.Post, FileApi.renamePath(workspace(), id), body))
    }

    override suspend fun keep(id: FileId): FileEntry = answerOf(FileEntry.serializer(), request(HttpMethod.Post, FileApi.keepPath(workspace(), id)))

    override suspend fun delete(id: FileId) {
        request(HttpMethod.Delete, FileApi.filePath(workspace(), id))
    }

    /** A successful answer to [method] [path] with the JSON [body]. */
    private suspend fun request(method: HttpMethod, path: String, body: String? = null): HttpResponse {
        val token = bearerTokenOf(credentials)
        val response = exchange {
            httpClient.request(baseUrl + path) {
                this.method = method
                authenticate(token)
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }
        }
        check(response, refusable = true)
        return response
    }

    private fun HttpRequestBuilder.onPage(pageId: PageId?) {
        if (pageId != null) parameter(FileApi.PAGE_PARAMETER, pageId.value)
    }

    private fun HttpRequestBuilder.authenticate(token: String?) {
        token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        expectUser(credentials)
    }

    private suspend fun exchange(request: suspend () -> HttpResponse): HttpResponse = try {
        request()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: SyncTransportException) {
        throw failure
    } catch (failure: Exception) {
        throw SyncTransportException.Network(failure.message ?: "request failed", failure)
    }

    /** Throws for anything but a success; [refusable]: other 4xx with a code are [FileRefusedException]. */
    private suspend fun check(response: HttpResponse, refusable: Boolean) {
        val status = response.status
        if (status.value in 200..299) return
        val code = errorCode(response)
        when {
            status == HttpStatusCode.Unauthorized -> throw SyncTransportException.Unauthorized()
            status == HttpStatusCode.PayloadTooLarge && code == SyncErrors.QUOTA_EXCEEDED -> throw SyncTransportException.QuotaExceeded()
            status == HttpStatusCode.ServiceUnavailable -> throw SyncTransportException.Busy()
            status == HttpStatusCode.TooManyRequests -> throw SyncTransportException.Network("rate limited")
            refusable && code != null && status.value in 400..499 -> throw FileRefusedException(code)
            else -> throw SyncTransportException.Protocol("HTTP ${status.value}: ${code ?: "no error body"}")
        }
    }

    private suspend fun errorCode(response: HttpResponse): String? = try {
        HikiJson.client.decodeFromString(SyncErrorBody.serializer(), response.bodyAsText()).error
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        null
    }

    private suspend fun decodeInfo(response: HttpResponse): FileInfo = answerOf(FileInfo.serializer(), response)

    private suspend fun <Answer> answerOf(serializer: KSerializer<Answer>, response: HttpResponse): Answer = try {
        HikiJson.client.decodeFromString(serializer, response.bodyAsText())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        throw SyncTransportException.Protocol("Undecodable file answer", failure)
    }

    private companion object {
        val UPLOAD_TIMEOUT = 120.seconds
    }
}
