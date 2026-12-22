package io.hiki.storage

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

actual fun createSyncHttpClient(): HttpClient = HttpClient(Darwin) { configureForSync() }
