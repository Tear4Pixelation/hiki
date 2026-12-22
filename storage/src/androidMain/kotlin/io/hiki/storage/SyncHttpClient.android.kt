package io.hiki.storage

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

actual fun createSyncHttpClient(): HttpClient = HttpClient(OkHttp) { configureForSync() }
