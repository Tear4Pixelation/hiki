@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.storage

import kotlinx.coroutines.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.w3c.dom.Worker
import kotlin.js.Promise

/**
 * [FeedStager] of the web: the session database's own SQLite worker ([worker], database [fileName]) fetches the first
 * feed and stages its pages and blocks (`hikiStageFeed` in storage/web-worker/worker.js, docs/web-load-perf.md P1). The
 * reply comes over a MessagePort of its own, so the SQLite driver, which owns the worker's `onmessage`, never sees it.
 */
internal class WebFeedStager(private val worker: Worker, private val fileName: String) : FeedStager {
    override suspend fun stageFeed(request: FeedHttpRequest): StagedFeed? {
        val headers = Json.encodeToString(request.headers)
        val reply = try {
            stageFeedInWorker(worker, fileName, request.url, headers, specJson).await<JsString>().toString()
        } catch (failure: kotlin.coroutines.cancellation.CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            throw SyncTransportException.Network(failure.message ?: "feed failed", failure)
        }
        val answer = replyJson.decodeFromString(StageFeedReply.serializer(), reply)
        answer.error?.let { throw SyncTransportException.Network("feed failed in the database worker: $it") }
        if (answer.status != null) return null
        return StagedFeed(answer.staged ?: 0, answer.lines.orEmpty())
    }

    private companion object {
        val specJson: String by lazy { FeedStagingSpec.toJson().toString() }
        val replyJson = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
private class StageFeedReply(
    val status: Int? = null,
    val staged: Long? = null,
    val lines: List<String>? = null,
    val error: String? = null,
)

/** Posts `hikiStageFeed` with a port of its own and resolves to the reply as JSON text. */
private fun stageFeedInWorker(worker: Worker, fileName: String, url: String, headersJson: String, specJson: String): Promise<JsString> = js(
    """new Promise((resolve, reject) => {
        const channel = new MessageChannel();
        channel.port1.onmessage = (event) => {
            channel.port1.close();
            try {
                resolve(JSON.stringify(event.data));
            } catch (failure) {
                reject(failure);
            }
        };
        worker.postMessage(
            { id: -1, data: { cmd: 'hikiStageFeed', fileName: fileName, url: url, headers: JSON.parse(headersJson), spec: specJson, port: channel.port2 } },
            [channel.port2],
        );
    })""",
)
