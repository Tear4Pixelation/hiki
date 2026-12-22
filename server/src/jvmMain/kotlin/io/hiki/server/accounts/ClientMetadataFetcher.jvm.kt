package io.hiki.server.accounts

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.java.Java
import io.ktor.http.Url
import java.net.InetAddress

/** The JDK's HttpClient (Ktor's Java engine): the JDK's trust store and hostname verification, through [proxyUrl]. */
internal actual fun metadataHttpClient(proxyUrl: String): HttpClient? = HttpClient(Java) {
    engine { proxy = ProxyBuilder.http(Url(proxyUrl)) }
    followRedirects = false
    expectSuccess = false
}

internal actual fun metadataFetchUnavailableReason(): String? = null

internal actual fun resolveAllAddresses(host: String): List<String> =
    runCatching { InetAddress.getAllByName(host).mapNotNull { it.hostAddress } }.getOrDefault(emptyList())
