package io.hiki.server.accounts

import io.hiki.server.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.curl.Curl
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
import platform.posix.AF_UNSPEC
import platform.posix.R_OK
import platform.posix.SOCK_STREAM
import platform.posix.access
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo

/**
 * Where a CA bundle usually is (Debian/Ubuntu and the container image, Fedora/RHEL, openSUSE, Alpine and Arch): Ktor's
 * Curl engine links its own OpenSSL, whose compiled-in default path isn't the system's, so the bundle is named
 * explicitly. `SSL_CERT_FILE` comes first.
 */
private val caBundleCandidates = listOf(
    "/etc/ssl/certs/ca-certificates.crt",
    "/etc/pki/tls/certs/ca-bundle.crt",
    "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem",
    "/etc/ssl/ca-bundle.pem",
    "/etc/ssl/cert.pem",
)

private val caBundle: String? by lazy {
    (listOfNotNull(environmentVariable("SSL_CERT_FILE")?.takeIf { it.isNotBlank() }) + caBundleCandidates).firstOrNull { access(it, R_OK) == 0 }
}

/** Ktor's Curl engine (libcurl with OpenSSL, linked statically), the CA bundle found on this system, through [proxyUrl]. */
internal actual fun metadataHttpClient(proxyUrl: String): HttpClient? {
    val bundle = caBundle ?: return null
    return HttpClient(Curl) {
        engine {
            proxy = ProxyBuilder.http(Url(proxyUrl))
            caInfo = bundle
        }
        followRedirects = false
        expectSuccess = false
    }
}

/**
 * Curl reads `no_proxy` from the environment and would then connect by itself, past the pinned tunnel (the transport
 * throws such an answer away, but the request would have been made): with it set, metadata documents stay off.
 */
internal actual fun metadataFetchUnavailableReason(): String? = when {
    caBundle == null -> "no CA bundle found (set SSL_CERT_FILE, or install ca-certificates)"
    listOf("no_proxy", "NO_PROXY").any { !environmentVariable(it).isNullOrBlank() } -> "no_proxy is set (libcurl would bypass the pinned connection)"
    else -> null
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun resolveAllAddresses(host: String): List<String> = memScoped {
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
