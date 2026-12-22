@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.storage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.await
import kotlin.js.Promise

/**
 * Requests the Web Lock [name]. Resolves to the lock's release function once held, or to null if [ifAvailable] and
 * another tab holds it. Browsers without the Web Locks API (before Safari 15.4) get a no-op release: no protection,
 * but the app still works in a single tab.
 */
private fun requestWebLock(name: String, ifAvailable: Boolean): Promise<JsAny?> = js(
    """
    (typeof navigator !== 'undefined' && navigator.locks)
        ? new Promise((resolve) => {
            navigator.locks.request(name, { ifAvailable: ifAvailable }, (lock) => {
                if (!lock) { resolve(null); return undefined; }
                return new Promise((release) => resolve(release));
            });
        })
        : Promise.resolve(() => {})
    """,
)

private fun callRelease(release: JsAny): Unit = js("release()")

private fun openBroadcastChannel(name: String): JsAny = js("new BroadcastChannel(name)")

private fun postToChannel(channel: JsAny, message: String): Unit = js("channel.postMessage(message)")

private fun listenOnChannel(channel: JsAny, listener: (String) -> Unit): Unit =
    js("channel.addEventListener('message', (event) => { if (typeof event.data === 'string') listener(event.data); })")

/** [TabLockPlatform] on the Web Locks API (one lock per slot, [TabSlots.lockName]) and a BroadcastChannel named [TabLock.LOCK_NAME]. */
class WebTabLockPlatform : TabLockPlatform {
    private val channel: JsAny = openBroadcastChannel(TabLock.LOCK_NAME)

    override suspend fun tryAcquire(name: String): HeldLock? =
        requestWebLock(name, ifAvailable = true).await<JsAny?>()?.let(::releaseOnce)

    override suspend fun acquireWhenFree(name: String): HeldLock =
        releaseOnce(requireNotNull(requestWebLock(name, ifAvailable = false).await<JsAny?>()))

    override fun broadcast(message: String) = postToChannel(channel, message)

    override fun listen(listener: (String) -> Unit) = listenOnChannel(channel, listener)

    private fun releaseOnce(release: JsAny): HeldLock {
        var released = false
        return HeldLock {
            if (!released) {
                released = true
                callRelease(release)
            }
        }
    }
}

/**
 * The web client's tab-slot lock. Observe [TabLock.state] and open the store ([openWebStore]) only as
 * [TabLockState.Owner], on that slot's pool ([TabSlots.poolName]); [beforeRelease] must flush pending edits and close
 * the store. [platform] is shared with [StaleSlotCleanup].
 */
fun createWebTabLock(scope: CoroutineScope, platform: TabLockPlatform = WebTabLockPlatform(), beforeRelease: suspend () -> Unit): TabLock =
    TabLock(platform, scope, beforeRelease)
