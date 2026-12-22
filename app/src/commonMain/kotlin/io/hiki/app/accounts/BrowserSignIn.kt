package io.hiki.app.accounts

import io.hiki.core.accounts.AppTokenRequest
import io.hiki.core.accounts.AppTokenResponse
import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Where the browser sends the user back after `/login/app` (A36): a desktop loopback listener
 * (`http://127.0.0.1:<random port>/callback`, RFC 8252), or Android's `io.hiki:/callback`. Closed after one sign-in.
 */
interface SignInRedirect {
    /** The `redirect` parameter, exactly as the token exchange must repeat it. */
    val redirectUri: String

    /** The first callback's query parameters (`code` and `state`, or `error`). Suspends until it arrives. */
    suspend fun awaitCallback(): Map<String, String>

    /** Stops listening (the loopback server, a pending Android callback). */
    fun close()
}

/** What a platform provides for the browser sign-in (desktop, Android; the web signs in with its cookie instead). */
interface BrowserSignInPlatform {
    /** The device's name for "Sign in to Hiki on <device>?" and the devices list ("Hiki on jan-thinkpad"). */
    val deviceName: String

    /** [count] bytes from the platform's CSPRNG (`SecureRandom`): the PKCE verifier and the state. */
    fun randomBytes(count: Int): ByteArray

    /** Starts listening for the callback (per sign-in). [serverOrigin] is the server being signed in to. */
    suspend fun openRedirect(serverOrigin: String): SignInRedirect

    /** Opens [url] in the system browser; false if no browser could be opened (the UI shows the link to copy). */
    fun openBrowser(url: String): Boolean
}

/** How a browser sign-in ended (ui-login.md §4 "Add server and sign in", Variant Browser). */
sealed interface BrowserSignInResult {
    /** Signed in: the app session (store [response]'s token through the token store, never log it). */
    data class Success(val response: AppTokenResponse) : BrowserSignInResult {
        override fun toString(): String = "Success(user=${response.user.username})"
    }

    /** "Sign-in cancelled": the user chose Cancel on the confirm page (`error=access_denied`). */
    data object Cancelled : BrowserSignInResult

    /** "Sign-in timed out" (10 minutes, the server's request lifetime). */
    data object TimedOut : BrowserSignInResult

    /**
     * The callback's `state` isn't this sign-in's: a callback this app didn't start (another sign-in, or a page trying
     * to inject a code). The code is never exchanged. "Something went wrong. Try again".
     */
    data object StateMismatch : BrowserSignInResult

    /** The browser couldn't be opened; [url] is shown to copy into one. */
    data class BrowserUnavailable(val url: String) : BrowserSignInResult

    /** The exchange was refused: `invalidGrant` (code expired or used), `rateLimited` (+ [retryAfterSeconds]), `setupRequired`. */
    data class Refused(val error: String?, val retryAfterSeconds: Long?) : BrowserSignInResult

    /** The server couldn't be reached for the exchange. */
    data class Unreachable(val message: String) : BrowserSignInResult
}

/** The app sign-in through the system browser with PKCE (A36, decided): build the URL, wait, check, exchange. */
object BrowserSignIn {
    /** The server's request lifetime (ui-login.md §3): after it, "Sign-in timed out". */
    val TIMEOUT: Duration = 10.minutes

    /** Bytes of the random `state`. */
    private const val STATE_BYTES = 16

    /**
     * `https://<host>/login/app?challenge=…&redirect=…&device=…&state=…[&login_hint=…]`. Only the challenge travels, never
     * the verifier; there is no token in it.
     */
    fun signInUrl(origin: String, challenge: String, redirect: String, deviceName: String, state: String, loginHint: String?): String {
        val parameters = buildList {
            add("challenge" to challenge)
            add("redirect" to redirect)
            add("device" to deviceName)
            add("state" to state)
            if (loginHint != null) add("login_hint" to loginHint)
        }
        return origin.trimEnd('/') + AccountHttpApi.APP_LOGIN_PATH + "?" +
            parameters.joinToString("&") { (name, value) -> "$name=${value.encodeURLParameter()}" }
    }

    /**
     * Runs one sign-in: a fresh verifier (32 CSPRNG bytes) and state, the redirect listener, the browser, then waits up
     * to [timeout] for the callback, checks its state and exchanges the code at `POST /api/v1/auth/app/token`.
     * [onWaiting] gets the URL once the browser was opened ("Open browser again" reopens it). Cancelling the calling
     * coroutine cancels the sign-in (Cancel on "Waiting for your browser…").
     */
    suspend fun run(
        origin: String,
        api: AccountHttpApi,
        platform: BrowserSignInPlatform,
        loginHint: String? = null,
        timeout: Duration = TIMEOUT,
        onWaiting: (url: String) -> Unit = {},
    ): BrowserSignInResult {
        val pkce = Pkce.create(platform.randomBytes(Pkce.VERIFIER_BYTES))
        val state = Pkce.base64Url.encode(platform.randomBytes(STATE_BYTES))
        val redirect = platform.openRedirect(origin)
        try {
            val url = signInUrl(origin, pkce.challenge, redirect.redirectUri, platform.deviceName, state, loginHint)
            if (!platform.openBrowser(url)) return BrowserSignInResult.BrowserUnavailable(url)
            onWaiting(url)
            val callback = withTimeoutOrNull(timeout) { redirect.awaitCallback() } ?: return BrowserSignInResult.TimedOut
            return finish(callback, state, pkce, redirect.redirectUri, api)
        } finally {
            redirect.close()
        }
    }

    /** Checks a callback against [expectedState] and exchanges its code (pure apart from [api]; tested). */
    suspend fun finish(callback: Map<String, String>, expectedState: String, pkce: Pkce, redirectUri: String, api: AccountHttpApi): BrowserSignInResult {
        if (callback["state"] != expectedState) return BrowserSignInResult.StateMismatch
        if (callback["error"] != null) return BrowserSignInResult.Cancelled
        val code = callback["code"] ?: return BrowserSignInResult.StateMismatch
        return when (val exchanged = api.exchangeAppCode(AppTokenRequest(code, pkce.verifier, redirectUri))) {
            is AccountApiResult.Success -> BrowserSignInResult.Success(exchanged.value)
            is AccountApiResult.Refused -> BrowserSignInResult.Refused(exchanged.error, exchanged.retryAfterSeconds)
            is AccountApiResult.SessionEnded -> BrowserSignInResult.Refused(exchanged.body.error, null)
            is AccountApiResult.Unreachable -> BrowserSignInResult.Unreachable(exchanged.message)
        }
    }
}
