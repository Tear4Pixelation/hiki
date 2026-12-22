package io.hiki.server.accounts

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.winhttp.WinHttp
import io.ktor.http.Url
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import platform.windows.AF_UNSPEC
import platform.windows.SOCK_STREAM
import platform.posix.WSADATA
import platform.posix.WSAStartup
import platform.windows.addrinfo
import platform.windows.freeaddrinfo
import platform.windows.getaddrinfo

/** Ktor's WinHttp engine: the system's winhttp.dll, its TLS and certificate store (no bundle), through [proxyUrl]. */
internal actual fun metadataHttpClient(proxyUrl: String): HttpClient? = HttpClient(WinHttp) {
    engine { proxy = ProxyBuilder.http(Url(proxyUrl)) }
    followRedirects = false
    expectSuccess = false
}

internal actual fun metadataFetchUnavailableReason(): String? = null

/** Winsock must be started before `getaddrinfo` (Ktor's sockets start it too; the count is per call, never released). */
@OptIn(ExperimentalForeignApi::class)
private val winsockStarted: Boolean by lazy {
    memScoped {
        val data = alloc<WSADATA>()
        WSAStartup(0x0202u, data.ptr) == 0
    }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun resolveAllAddresses(host: String): List<String> {
    if (!winsockStarted) return emptyList()
    return memScoped {
        val hints = alloc<addrinfo>()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        val result = alloc<CPointerVar<addrinfo>>()
        if (getaddrinfo(host, null, hints.ptr, result.ptr) != 0) return@memScoped emptyList()
        try {
            val addresses = ArrayList<String>()
            var node = result.value
            while (node != null) {
                val info = node.pointed
                val socketAddress = info.ai_addr
                if (socketAddress != null) {
                    val bytes = socketAddress.reinterpret<ByteVar>()
                    SocketAddressText.of(info.ai_addrlen.toLong()) { index -> bytes[index] }?.let(addresses::add)
                }
                node = info.ai_next
            }
            addresses.distinct()
        } finally {
            freeaddrinfo(result.value)
        }
    }
}
