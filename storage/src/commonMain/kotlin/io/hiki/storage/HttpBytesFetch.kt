package io.hiki.storage

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException

/** One answer of [HttpBytesFetch.get]: the status (0 when the request failed) and the body ([bytes] null then). */
class FetchedBytes(val status: Int, val bytes: ByteArray?)

/**
 * A signed-in `GET` of raw bytes from the account's server (the favicon proxy, docs/links.md §3.5): the sync
 * credentials' bearer token and expected user, like the sync and file transports.
 */
class HttpBytesFetch(
    baseUrl: String,
    private val credentials: SyncCredentials,
    private val httpClient: HttpClient = createSyncHttpClient(),
) {
    private val baseUrl = baseUrl.trimEnd('/')

    suspend fun get(path: String): FetchedBytes = try {
        val token = bearerTokenOf(credentials)
        val response = httpClient.get(baseUrl + path) {
            if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
            expectUser(credentials)
        }
        val status = response.status.value
        FetchedBytes(status, if (status in 200..299) response.readRawBytes() else null)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        FetchedBytes(0, null)
    }
}
