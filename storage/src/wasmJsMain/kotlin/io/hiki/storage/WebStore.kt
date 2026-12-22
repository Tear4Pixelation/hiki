@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.storage

import androidx.sqlite.driver.web.WebWorkerSQLiteDriver
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.w3c.dom.Worker
import kotlin.js.Promise

/**
 * A new SQLite worker (storage/web-worker/worker.js, an npm package webpack resolves and bundles). A worker that fails
 * to load or throws outside a request fires `error` on this side only; it is logged to the page's console, where it
 * would otherwise never appear.
 */
internal fun createSqliteWorker(): Worker = js(
    """(() => {
        const worker = new Worker(new URL("hiki-sqlite-worker/worker.js", import.meta.url), { type: "module" });
        worker.addEventListener("error", (event) => console.error("Hiki: the database worker failed: " +
            (event.message || "its script could not be loaded") + (event.filename ? " (" + event.filename + ":" + event.lineno + ")" : "")));
        worker.addEventListener("messageerror", () => console.error("Hiki: the database worker sent a message that could not be read."));
        return worker;
    })()""",
)

/**
 * Sends one of Hiki's own commands ([command], with [fileName]) to [worker] and resolves to its reply's data as JSON
 * text. Rejects when the worker answers with an error, fails (`error`), or doesn't answer within [timeoutMillis].
 * The reply comes over a MessagePort of its own, so this also works on a worker whose database is open: the SQLite
 * driver, which owns the worker's messages, never sees it (docs/web-load-perf.md P7).
 */
private fun workerRequest(worker: Worker, command: String, fileName: String, timeoutMillis: Int): Promise<JsString> = js(
    """new Promise((resolve, reject) => {
        const channel = new MessageChannel();
        let timer = null;
        const finish = (settle, value) => {
            clearTimeout(timer);
            channel.port1.close();
            worker.removeEventListener("error", onError);
            settle(value);
        };
        channel.port1.onmessage = (event) => {
            const message = event.data;
            if (message && message.error) finish(reject, new Error(message.error));
            else finish(resolve, JSON.stringify(message ? message.data : null));
        };
        const onError = (event) => finish(reject, new Error("the database worker failed: " + (event.message || "its script could not be loaded")));
        worker.addEventListener("error", onError);
        timer = setTimeout(() => finish(reject, new Error("the database worker did not answer within " + Math.round(timeoutMillis / 1000) + " s")), timeoutMillis);
        worker.postMessage({ id: 1, data: { cmd: command, fileName: fileName, port: channel.port2 } }, [channel.port2]);
    })""",
)

/**
 * How long the database worker may take to load SQLite (`hikiPing`) or to answer one of Hiki's commands (which wait at
 * most ~5 s for another tab to release the storage). Generous for a slow device; a hung worker becomes an error.
 */
private const val WORKER_TIMEOUT_MILLIS = 30_000

/**
 * The database worker could not be used: its script didn't load, SQLite didn't start, it failed, or it didn't answer
 * in time ([WORKER_TIMEOUT_MILLIS]). Unlike [StorageUnavailableException] (storage held by another tab), a reload or a
 * retry may help, and the message names what happened.
 */
class DatabaseWorkerException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Sends [command] to [worker] (see [workerRequest]); failures become [DatabaseWorkerException]. */
internal suspend fun sendWorkerCommand(worker: Worker, command: String, fileName: String = ""): String {
    val reply = try {
        workerRequest(worker, command, fileName, WORKER_TIMEOUT_MILLIS).await<JsString>()
    } catch (failure: kotlin.coroutines.cancellation.CancellationException) {
        throw failure
    } catch (failure: Throwable) {
        throw DatabaseWorkerException("The database worker failed ($command): ${failure.message}", failure)
    }
    return reply.toString()
}

/** Waits until [worker] has loaded SQLite and answers (or throws [DatabaseWorkerException]). */
internal suspend fun awaitWorkerReady(worker: Worker) {
    sendWorkerCommand(worker, "hikiPing")
}

/**
 * Waits until [worker] is ready ([awaitWorkerReady]) and selects the SAH pool [poolName] (the tab slot's,
 * [TabSlots.poolName]) before anything installs it.
 */
internal suspend fun awaitWorkerOnPool(worker: Worker, poolName: String) {
    awaitWorkerReady(worker)
    sendWorkerCommand(worker, "hikiUsePool", poolName)
}

/** OPFS needs a secure context (https or localhost) and a browser that supports it. */
private fun isOpfsAvailable(): Boolean =
    js("window.isSecureContext === true && !!(navigator.storage && navigator.storage.getDirectory)")

/** Asks the browser not to evict our storage. Resolves to false if denied or unsupported. */
private fun requestPersistentStorage(): Promise<JsBoolean> =
    js("(navigator.storage && navigator.storage.persist) ? navigator.storage.persist() : Promise.resolve(false)")

/**
 * Opens the web client database: SQLite-Wasm in a Web Worker, stored in OPFS. Only when this browser context has no
 * OPFS at all (insecure context, old browser) is the database in memory, explicitly and with a [HikiStore.warning].
 * If OPFS exists but the database cannot be opened (e.g. another tab still holds it), this throws
 * [StorageUnavailableException] instead of silently using memory. A worker that doesn't load or start SQLite in time
 * throws [DatabaseWorkerException] (never a permanent wait). Closing the store releases the OPFS handles and
 * terminates the worker, so a tab taking over can open the database right away. [inMemory] (M8.5, anonymous link
 * holders, A25 (46)) asks for the in-memory database explicitly: no OPFS file, nothing kept on the device, no warning.
 * [poolName] is the tab slot's SAH pool ([TabSlots.poolName], docs/operations.md §5.4): each slot has its own files.
 */
suspend fun openWebStore(
    fileName: String = "hiki-client.db",
    inMemory: Boolean = false,
    poolName: String = TabSlots.poolName(TabSlots.PRIMARY),
    /**
     * Keeps the worker for the next store of [poolName] after this one closes ([SlotWorker]): a workspace switch then
     * opens the next database in the running worker instead of starting another (loading SQLite, taking over the
     * pool). Only for the tab's own session databases.
     */
    reuseWorker: Boolean = false,
    /** Nothing on the console, even with `?debugTiming` (a start's prepared database, docs/web-load-perf.md P7). */
    quiet: Boolean = false,
): HikiStore {
    val opfsAvailable = !inMemory && isOpfsAvailable()
    if (opfsAvailable && reuseWorker) return openInSlotWorker(fileName, poolName, quiet)
    val persistGranted = opfsAvailable && persistentStorageGranted()
    val warning = when {
        inMemory -> null
        !opfsAvailable ->
            "This browser context has no persistent storage (needs https or localhost). Changes are lost on reload."
        !persistGranted ->
            "The browser did not grant persistent storage. Data is saved, but the browser may delete it when space runs low."
        else -> null
    }
    val worker = createSqliteWorker()
    try {
        awaitWorkerOnPool(worker, poolName)
    } catch (failure: Throwable) {
        worker.terminate()
        throw failure
    }
    return try {
        SqliteHikiStore.open(
            driver = WebWorkerSQLiteDriver(worker),
            // ":memory:" is the worker's explicit in-memory request; it never falls back to it by itself.
            fileName = if (opfsAvailable) fileName else ":memory:",
            isPersistent = opfsAvailable,
            warning = warning,
            afterClose = { worker.terminate() },
        )
    } catch (failure: NewerSchemaException) {
        worker.terminate()
        throw failure
    } catch (failure: StoreIntegrityException) {
        worker.terminate()
        throw failure
    } catch (failure: Exception) {
        worker.terminate()
        throw StorageUnavailableException("The local database could not be opened: ${failure.message}", failure)
    }
}

/** The browser's answer to [requestPersistentStorage], asked once per page (it doesn't change while the page lives). */
private var persistentStorageAnswer: Boolean? = null

private suspend fun persistentStorageGranted(): Boolean =
    persistentStorageAnswer ?: requestPersistentStorage().await<JsBoolean>().toBoolean().also { persistentStorageAnswer = it }

private fun persistentStorageWarning(granted: Boolean): String? = if (granted) {
    null
} else {
    "The browser did not grant persistent storage. Data is saved, but the browser may delete it when space runs low."
}

/**
 * The tab's SQLite worker between two session databases (roadmap bug "Long Workspace Switch Time when Offline",
 * 2026-12-01): starting a worker loads and compiles SQLite and takes the slot's SAH pool over, which a switch paid
 * every time. A store opened with `reuseWorker` hands its worker back here when it closes, **only** if the worker
 * says every database is closed and the pool's access handles are released (`hikiReleased`): then another tab, or
 * a short-lived worker of [WebDatabaseFiles], can take the pool exactly as after `terminate()`, and the next store of
 * the same pool opens in it at once (the pool is acquired again, re-reading its files). Anything else (no answer, a
 * database still open, an older worker without the command) terminates it, as before.
 */
private class SlotWorker(val poolName: String, val worker: Worker)

/** At most one: a tab uses one slot's pool (a different slot reloads the page). */
private var parkedWorker: SlotWorker? = null

/** The worker of each pool with an open store of [openInSlotWorker] ([withPoolWorker] uses it). */
private val openSlotWorkers = HashMap<String, Worker>()

/** How long a closing store waits for the worker's `hikiReleased` before terminating it instead. */
private const val RELEASE_CHECK_TIMEOUT_MILLIS = 1_000L

@Serializable
private class ReleasedReply(val released: Boolean = false)

private val releasedJson = Json { ignoreUnknownKeys = true }

private suspend fun takeSlotWorker(poolName: String): Worker {
    parkedWorker?.let { parked ->
        parkedWorker = null
        if (parked.poolName == poolName) return parked.worker
        parked.worker.terminate()
    }
    val worker = createSqliteWorker()
    try {
        awaitWorkerOnPool(worker, poolName)
    } catch (failure: Throwable) {
        worker.terminate()
        throw failure
    }
    return worker
}

/**
 * Runs [block] on a worker of [poolName] for Hiki's own commands ([WebDatabaseFiles]: list or delete files while no
 * database of the pool is open). docs/web-load-perf.md: a start asked for the slot's file names twice (the legacy
 * database check, the unused-database sweep), each on a new worker that loaded SQLite and installed the pool, and then
 * started a third for the session. Now the parked worker of the same pool is used when there is one, and a worker left
 * holding nothing is parked afterwards (when no other is), so the session's [openInSlotWorker] starts in it at once.
 * A worker that failed, or another pool's while one is parked, is terminated as before.
 */
internal suspend fun <Result> withPoolWorker(poolName: String, block: suspend (Worker) -> Result): Result {
    // A store of the pool is open (the session's, or the start's prepared one, docs/web-load-perf.md P7): its worker
    // holds the pool, so another worker would wait for it in vain. Its commands answer over their own port.
    openSlotWorkers[poolName]?.let { return block(it) }
    val parked = parkedWorker?.takeIf { it.poolName == poolName }
    val worker = if (parked != null) {
        parkedWorker = null
        parked.worker
    } else {
        val created = createSqliteWorker()
        try {
            sendWorkerCommand(created, "hikiUsePool", poolName)
        } catch (failure: Throwable) {
            created.terminate()
            throw failure
        }
        created
    }
    var succeeded = false
    try {
        val result = block(worker)
        succeeded = true
        return result
    } finally {
        if (succeeded && parkedWorker == null) parkSlotWorker(poolName, worker) else worker.terminate()
    }
}

/** The driver's message handler goes with its store, so a later reply never reaches a closed connection. */
private fun detachDriver(worker: Worker): Unit = js("{ worker.onmessage = null; }")

private suspend fun parkSlotWorker(poolName: String, worker: Worker) {
    detachDriver(worker)
    // Also when the close was cancelled (a window closing, a timed-out switch): the check is short and decides.
    val released = withContext(NonCancellable) {
        try {
            withTimeoutOrNull(RELEASE_CHECK_TIMEOUT_MILLIS) {
                releasedJson.decodeFromString(ReleasedReply.serializer(), sendWorkerCommand(worker, "hikiReleased")).released
            } == true
        } catch (failure: Exception) {
            false
        }
    }
    if (!released) {
        worker.terminate()
        return
    }
    parkedWorker?.worker?.terminate()
    parkedWorker = SlotWorker(poolName, worker)
}

private suspend fun openInSlotWorker(fileName: String, poolName: String, quiet: Boolean): HikiStore {
    // Quiet: a start's prepared database (P7) names nothing on the console before its account is confirmed.
    val timing = if (quiet) null else WebStoreTiming(fileName)
    val warning = persistentStorageWarning(persistentStorageGranted())
    val worker = takeSlotWorker(poolName)
    timing?.mark("worker ready")
    return try {
        SqliteHikiStore.open(
            driver = WebWorkerSQLiteDriver(worker),
            fileName = fileName,
            isPersistent = true,
            warning = warning,
            afterClose = {
                if (openSlotWorkers[poolName] === worker) openSlotWorkers.remove(poolName)
                parkSlotWorker(poolName, worker)
            },
        ).also { store ->
            openSlotWorkers[poolName] = worker
            timing?.mark("database open")
            // The session's first feed is staged by this worker (docs/web-load-perf.md P1).
            store.feedStager = WebFeedStager(worker, fileName)
        }
    } catch (failure: NewerSchemaException) {
        worker.terminate()
        throw failure
    } catch (failure: StoreIntegrityException) {
        worker.terminate()
        throw failure
    } catch (failure: Exception) {
        worker.terminate()
        throw StorageUnavailableException("The local database could not be opened: ${failure.message}", failure)
    }
}

/** `?debugTiming` in the address: the store's opening steps on the console (off by default). */
private class WebStoreTiming(private val fileName: String) {
    private val started = performanceNow()

    fun mark(step: String) {
        if (debugTimingRequested) println("Hiki timing: store $fileName: $step after ${(performanceNow() - started).toLong()} ms")
    }
}

private val debugTimingRequested: Boolean by lazy { debugTimingInAddress() }

private fun performanceNow(): Double = js("performance.now()")

private fun debugTimingInAddress(): Boolean = js("new URLSearchParams(window.location.search).has('debugTiming')")
