package io.hiki.server

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.model.Row
import io.hiki.core.operations.ConfirmedOperation
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.PushRequest
import io.hiki.core.sync.PushResponse
import io.hiki.core.sync.SyncApi
import io.ktor.client.HttpClient
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

internal fun freshDataDirectory(): String = "$SystemTemporaryDirectory/hiki-server-test-${Random.nextLong().toULong()}"

internal fun freshConfig() = ServerConfig(dataDirectory = freshDataDirectory())

/** A data directory with its access token created up front, so tests know the token. */
internal class TestServer(val config: ServerConfig = freshConfig()) {
    val token: String

    init {
        prepareDataDirectory(config.dataDirectory)
        token = loadOrCreateAccessToken(config.dataDirectory).token
    }
}

/**
 * A client with the test engine's missing `Host` header (real HTTP/1.1 clients always send one) and, unless
 * [server] is null, the bearer token.
 */
internal fun ApplicationTestBuilder.testClient(
    server: TestServer?,
    host: String = "localhost:$DEFAULT_PORT",
    requestDefaults: DefaultRequest.DefaultRequestBuilder.() -> Unit = {},
): HttpClient = createClient {
    defaultRequest {
        header(HttpHeaders.Host, host)
        if (server != null) header(HttpHeaders.Authorization, "Bearer ${server.token}")
        requestDefaults(this)
    }
    install(WebSockets)
}

/** A simulated client device: ids and gap-free device sequences. */
internal class TestDevice(val deviceId: DeviceId = DeviceId.generate()) {
    var nextDeviceSequence = 1L

    fun operation(vararg changes: Change): Operation = Operation(
        operationId = OperationId.generate(),
        deviceId = deviceId,
        deviceSequence = nextDeviceSequence++,
        createdAt = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds()),
        changes = changes.toList(),
    )
}

internal fun position(key: String) = FractionalIndex(key)

internal fun createPage(pageId: PageId = PageId.generate(), title: String = "Page", parentId: PageId? = null, key: String = "a0") =
    Change.PageCreate(pageId, parentId, position(key), title)

internal fun createBlock(blockId: BlockId, pageId: PageId, text: String, key: String = "a0") =
    Change.BlockCreate(blockId, pageId, position(key), text)

internal suspend fun HttpClient.pushRaw(body: String, configure: HttpRequestBuilder.() -> Unit = {}): HttpResponse =
    post(SyncApi.OPERATIONS_PATH) {
        contentType(ContentType.Application.Json)
        header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
        configure()
        setBody(body)
    }

internal suspend fun HttpClient.push(vararg operations: Operation): PushResponse {
    val response = pushRaw(HikiJson.client.encodeToString(PushRequest.serializer(), PushRequest(operations.toList())))
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    return HikiJson.client.decodeFromString(PushResponse.serializer(), response.bodyAsText())
}

/** The device that reads feeds in tests unless one is given. */
internal val FEED_READER: DeviceId = DeviceId("00000000-0000-7000-8000-00000000feed")

/** A received feed (A18), split into its parts. */
internal class TestFeed(val lines: List<FeedLine>) {
    val access get() = lines.first().access ?: error("the feed has no access line first")
    val end get() = lines.last().end ?: error("the feed has no end line last")
    val rows: List<Row> get() = lines.mapNotNull { it.row }
    val cursor: String get() = end.cursor
}

internal fun parseFeed(body: String): TestFeed =
    TestFeed(body.lineSequence().filter { it.isNotEmpty() }.map { HikiJson.client.decodeFromString(FeedLine.serializer(), it) }.toList())

/** `GET /feed` as [device] after [cursor] (null: none, the whole state). */
internal suspend fun HttpClient.feed(device: DeviceId = FEED_READER, cursor: String? = null): TestFeed {
    val response = get(SyncApi.FEED_PATH) {
        header(SyncApi.DEVICE_HEADER, device.value)
        header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
        if (cursor != null) parameter(SyncApi.CURSOR_PARAMETER, cursor)
    }
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    return parseFeed(response.bodyAsText())
}

/** The whole state as feed lines (a fresh device's first feed): what the snapshot was before the row feed. */
internal suspend fun HttpClient.fullFeedLines(): List<FeedLine> = feed(DeviceId.generate()).lines

/** [SyncService.streamFeed] collected and parsed. */
internal suspend fun SyncService.feedOf(device: DeviceId = FEED_READER, cursor: String? = null, principalKey: String = LOCAL_OWNER_PRINCIPAL): TestFeed {
    val bytes = ArrayList<ByteArray>()
    streamFeed(FeedRequest(cursor, device, principalKey)) { bytes += it }
    return parseFeed(bytes.joinToString("") { it.decodeToString() })
}

/** The server's own log (never served to clients, A18): what the tests check about order and conflict copies. */
internal class ServerLog(val operations: List<ConfirmedOperation>, val latestSequence: Long)

internal suspend fun SyncService.log(after: Long = 0): ServerLog = ServerLog(operationLog(after, 100_000), latestSequence())

internal suspend fun ApplicationTestBuilder.serverLog(after: Long = 0): ServerLog = application.attributes[SyncServiceKey].log(after)
