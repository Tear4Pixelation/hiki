@file:OptIn(ExperimentalForeignApi::class)

package io.hiki.app.accounts

import io.hiki.app.currentWindow
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import platform.AuthenticationServices.ASPresentationAnchor
import platform.AuthenticationServices.ASWebAuthenticationPresentationContextProvidingProtocol
import platform.AuthenticationServices.ASWebAuthenticationSession
import platform.Foundation.NSURL
import platform.Foundation.NSURLComponents
import platform.Foundation.NSURLQueryItem
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecRandomDefault
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIWindow
import platform.darwin.NSObject

/**
 * iOS's [BrowserSignInPlatform]: the system's sign-in sheet (`ASWebAuthenticationSession`, sharing Safari's cookies).
 * It catches the server's redirect to `io.hiki:/callback`, the custom scheme of the Android app, which the server
 * accepts for any host (A36). The sheet gets the callback itself, so the scheme isn't registered in Info.plist and no
 * other app can take it. Main thread only.
 */
internal class IosSignInPlatform : BrowserSignInPlatform {
    private var pending: PendingRedirect? = null

    override val deviceName: String = "Hiki on ${UIDevice.currentDevice.model}"

    override fun randomBytes(count: Int): ByteArray {
        val bytes = ByteArray(count)
        val status = bytes.usePinned { pinned -> SecRandomCopyBytes(kSecRandomDefault, count.toULong(), pinned.addressOf(0)) }
        check(status == errSecSuccess) { "no secure random bytes (status $status)" }
        return bytes
    }

    override suspend fun openRedirect(serverOrigin: String): SignInRedirect {
        pending?.close()
        return PendingRedirect().also { pending = it }
    }

    override fun openBrowser(url: String): Boolean {
        val address = NSURL.URLWithString(url) ?: return false
        val redirect = pending
        if (redirect == null) {
            if (!UIApplication.sharedApplication.canOpenURL(address)) return false
            UIApplication.sharedApplication.openURL(address, options = emptyMap<Any?, Any>(), completionHandler = null)
            return true
        }
        return redirect.showSheet(address)
    }

    private inner class PendingRedirect : SignInRedirect {
        private val callback = CompletableDeferred<Map<String, String>>()
        private var sheet: ASWebAuthenticationSession? = null
        private val anchor = SheetAnchor()

        override val redirectUri: String = "$SCHEME:/callback"

        fun showSheet(address: NSURL): Boolean {
            sheet?.cancel()
            // The user may close the sheet and choose "Open browser again": a closed sheet doesn't end the sign-in, which
            // the app's own Cancel does.
            val session = ASWebAuthenticationSession(uRL = address, callbackURLScheme = SCHEME) { callbackUrl, _ ->
                if (callbackUrl != null) callback.complete(parametersOf(callbackUrl))
            }
            session.presentationContextProvider = anchor
            sheet = session
            return session.start()
        }

        override suspend fun awaitCallback(): Map<String, String> = callback.await()

        override fun close() {
            sheet?.cancel()
            sheet = null
            if (pending === this) pending = null
        }
    }

    private class SheetAnchor : NSObject(), ASWebAuthenticationPresentationContextProvidingProtocol {
        override fun presentationAnchorForWebAuthenticationSession(session: ASWebAuthenticationSession): ASPresentationAnchor =
            currentWindow() ?: UIWindow()
    }

    private companion object {
        const val SCHEME = "io.hiki"

        fun parametersOf(url: NSURL): Map<String, String> =
            NSURLComponents.componentsWithURL(url, resolvingAgainstBaseURL = false)?.queryItems.orEmpty()
                .filterIsInstance<NSURLQueryItem>()
                .associate { item -> item.name to item.value.orEmpty() }
    }
}
