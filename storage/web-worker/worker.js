// SQLite web worker for androidx.sqlite's WebWorkerSQLiteDriver.
//
// Implements the driver's message protocol (open / prepare / step / close).
// Based on the example worker in the androidx codebase (Apache License 2.0), changed to:
//  - store databases with the OPFS "SAH pool" VFS: needs no COOP/COEP headers and works in Safari,
//    but allows only one connection per origin at a time (one tab);
//  - open an in-memory database only when asked for one explicitly (file name ":memory:", chosen by the app when
//    OPFS is unavailable and shown as a warning); a failing OPFS open is an error, never a silent in-memory fallback;
//  - install the SAH pool lazily at open (retrying briefly, since another tab may still be releasing it) and
//    release its access handles (pauseVfs) when the last database closes, so a tab taking over can open it;
//  - use the SAH pool of this tab's slot (`hikiUsePool`, sent before anything else; docs/operations.md §5.4: up to
//    4 tabs, each with its own pool directory, since a pool holds handles to every file in it);
//  - handle requests strictly one after another (open is asynchronous);
//  - not log requests (they contain user data);
//  - reply to close requests and accept id 0.
import sqlite3InitModule from '@sqlite.org/sqlite-wasm';
import { LineSplitter, StagedRows, rowArguments } from './feed-rows.js';

let sqlite3 = null;
let sahPool = null;

// Slot 1's pool (the single-tab app's); `hikiUsePool` switches to another slot's before the pool is installed.
let sahPoolName = 'hiki-sahpool';
const SAH_POOL_NAME_PATTERN = /^hiki-sahpool(-slot[2-9])?$/;
const MEMORY_FILE_NAME = ':memory:';
// Another tab hands the pool over by closing its database; give it a moment before reporting failure.
const POOL_ATTEMPTS = 20;
const POOL_RETRY_MILLIS = 250;

const databases = new Map(); // databaseId -> oo1 database
const databaseFileNames = new Map(); // databaseId -> file name (hikiStageFeed finds its database by name)
const statements = new Map(); // statementId -> oo1 statement
let nextDatabaseId = 0;
let nextStatementId = 0;

// The MessagePort of the request being handled when it came with one (Hiki's own commands, WebStore.kt's
// workerRequest): its reply goes there, so the SQLite driver of an open database never sees it. Driver requests come
// without one and are answered on the worker itself, as always.
let currentPort = null;

function send(message) {
    if (currentPort !== null) currentPort.postMessage(message);
    else postMessage(message);
}

function reply(id, data) {
    send({ id: id, data: data });
}

function replyError(id, error) {
    send({ id: id, error: error && error.message ? error.message : String(error) });
}

/** The SAH pool with its access handles acquired: installed on first use, unpaused after a close released it. */
async function acquirePool() {
    let lastError = null;
    for (let attempt = 0; attempt < POOL_ATTEMPTS; attempt++) {
        try {
            if (sahPool === null) {
                sahPool = await sqlite3.installOpfsSAHPoolVfs({ name: sahPoolName, forceReinitIfPreviouslyFailed: true });
            } else if (sahPool.isPaused()) {
                await sahPool.unpauseVfs();
            }
            return sahPool;
        } catch (error) {
            lastError = error;
            await new Promise((resolve) => setTimeout(resolve, POOL_RETRY_MILLIS));
        }
    }
    throw new Error('OPFS storage is unavailable (is Hiki open in another tab?): ' +
        (lastError && lastError.message ? lastError.message : String(lastError)));
}

/** Free slots kept in the pool beyond its files: a database and its journal, plus room for the next one. */
const POOL_HEADROOM = 4;

async function openRequest(id, request) {
    try {
        let database;
        if (request.fileName === MEMORY_FILE_NAME) {
            database = new sqlite3.oo1.DB(MEMORY_FILE_NAME);
        } else {
            const pool = await acquirePool();
            // The pool's capacity is fixed at installation (6 files by default); every workspace of every account in this
            // browser keeps a database and its journal there (organizations make several per account likely), so the
            // pool grows before each open: "SAH pool is full" made the app's storage unavailable.
            if (pool.getFileCount() + POOL_HEADROOM > pool.getCapacity()) {
                await pool.reserveMinimumCapacity(pool.getFileCount() + POOL_HEADROOM);
            }
            database = new pool.OpfsSAHPoolDb('/' + request.fileName);
        }
        const databaseId = nextDatabaseId++;
        databases.set(databaseId, database);
        databaseFileNames.set(databaseId, request.fileName);
        reply(id, { databaseId: databaseId });
    } catch (error) {
        replyError(id, error);
    }
}

function prepareRequest(id, request) {
    const database = databases.get(request.databaseId);
    if (!database) return replyError(id, 'Invalid database ID: ' + request.databaseId);
    try {
        const statement = database.prepare(request.sql);
        const statementId = nextStatementId++;
        statements.set(statementId, statement);
        const columnNames = [];
        for (let i = 0; i < statement.columnCount; i++) {
            columnNames.push(sqlite3.capi.sqlite3_column_name(statement, i));
        }
        reply(id, {
            statementId: statementId,
            parameterCount: sqlite3.capi.sqlite3_bind_parameter_count(statement),
            columnNames: columnNames,
        });
    } catch (error) {
        replyError(id, error);
    }
}

function stepRequest(id, request) {
    const statement = statements.get(request.statementId);
    if (!statement) return replyError(id, 'Invalid statement ID: ' + request.statementId);
    try {
        const result = { rows: [], columnTypes: [] };
        statement.reset();
        statement.clearBindings();
        for (let i = 0; i < request.bindings.length; i++) {
            statement.bind(i + 1, request.bindings[i]);
        }
        while (statement.step()) {
            if (result.columnTypes.length === 0) {
                for (let i = 0; i < statement.columnCount; i++) {
                    result.columnTypes.push(sqlite3.capi.sqlite3_column_type(statement, i));
                }
            }
            result.rows.push(statement.get([]));
        }
        reply(id, result);
    } catch (error) {
        replyError(id, error);
    }
}

function closeRequest(id, request) {
    try {
        if (request.statementId !== undefined && request.statementId !== null) {
            const statement = statements.get(request.statementId);
            if (statement) {
                statement.finalize();
                statements.delete(request.statementId);
            }
        }
        if (request.databaseId !== undefined && request.databaseId !== null) {
            const database = databases.get(request.databaseId);
            if (database) {
                database.close();
                databases.delete(request.databaseId);
                databaseFileNames.delete(request.databaseId);
            }
            // Release the OPFS access handles, so another tab (or this one, later) can open the database.
            if (databases.size === 0 && sahPool !== null && !sahPool.isPaused()) sahPool.pauseVfs();
        }
        reply(id, {});
    } catch (error) {
        replyError(id, error);
    }
}

/** Releases the pool's access handles when no database is open (another tab may need them). */
function releasePoolIfIdle() {
    if (databases.size === 0 && sahPool !== null && !sahPool.isPaused()) sahPool.pauseVfs();
}

/**
 * Hiki's own commands (M8.4b, one database per server and workspace), sent by the app on a worker of its own while no
 * database is open: `hikiFileNames` lists the pool's databases, `hikiDeleteFile` deletes one with its journals (the
 * purge of a lost workspace, A21). `hikiPing` answers once SQLite has loaded: the app waits for it, with a timeout,
 * before it opens a database, so a worker that never starts is an error instead of a blank app.
 */
function pingRequest(id) {
    reply(id, {});
}

async function fileNamesRequest(id) {
    try {
        const pool = await acquirePool();
        const names = pool.getFileNames().map((name) => name.replace(/^\//, ''));
        releasePoolIfIdle();
        reply(id, { names: names });
    } catch (error) {
        replyError(id, error);
    }
}

async function deleteFileRequest(id, request) {
    try {
        for (const name of databaseFileNames.values()) {
            if (name === request.fileName) return replyError(id, 'The database ' + request.fileName + ' is open');
        }
        const pool = await acquirePool();
        let removed = false;
        for (const suffix of ['', '-journal', '-wal', '-shm']) {
            if (pool.unlink('/' + request.fileName + suffix)) removed = true;
        }
        releasePoolIfIdle();
        reply(id, { removed: removed });
    } catch (error) {
        replyError(id, error);
    }
}

/** Selects the SAH pool (`fileName` = its name, TabSlots.poolName) before it is installed; idempotent. */
function usePoolRequest(id, request) {
    const name = request.fileName;
    if (!SAH_POOL_NAME_PATTERN.test(name)) return replyError(id, 'Invalid SAH pool name: ' + name);
    if (sahPool !== null && name !== sahPoolName) return replyError(id, 'The SAH pool is already in use: ' + sahPoolName);
    sahPoolName = name;
    reply(id, {});
}

/** Deletes the whole pool (its directory with every database): a stale tab slot's storage (TabSlots.STALE_AFTER_MILLIS). */
async function removePoolRequest(id) {
    try {
        if (databases.size > 0) return replyError(id, 'A database of the pool is open');
        const pool = await acquirePool();
        await pool.removeVfs();
        sahPool = null;
        reply(id, { removed: true });
    } catch (error) {
        replyError(id, error);
    }
}

/**
 * Whether this worker holds nothing any more: no database open and the pool's access handles released (never
 * installed, or paused). The app keeps such a worker for the tab's next database instead of terminating it.
 */
function releasedRequest(id) {
    reply(id, { released: databases.size === 0 && (sahPool === null || sahPool.isPaused()) });
}

/**
 * `hikiStageFeed` (docs/web-load-perf.md P1): fetches a workspace's first feed (`url`, `headers`; the cookie goes with
 * it, same origin), parses its NDJSON lines and stages page and block rows into the staging tables of the open database
 * `fileName` itself, by the Kotlin spec (`spec`, FeedStagingSpec). Every other line goes back as its text, in order.
 * The reply goes to `port` (a MessagePort of its own, so the SQLite driver's messages never see it): `{status}` for an
 * answer other than 200, `{staged, lines}` when the stream ended, `{error}` when it failed.
 *
 * It doesn't hold up the request queue: the driver's statements go on while the feed streams. Rows are written in
 * short synchronous transactions between them, only while no transaction of the app's is open (autocommit), so they
 * never land inside one.
 */
function stageFeedRequest(_id, request) {
    const port = request.port;
    stageFeed(request).then(
        (result) => port.postMessage(result),
        (error) => port.postMessage({ error: error && error.message ? error.message : String(error) }),
    );
}

/** Rows collected before they are written (one short transaction). */
const STAGE_BATCH_ROWS = 2000;

async function stageFeed(request) {
    const spec = JSON.parse(request.spec);
    const response = await fetch(request.url, { headers: request.headers, credentials: 'same-origin', cache: 'no-store' });
    if (response.status !== 200) {
        try {
            await response.body.cancel();
        } catch (ignored) {
            // Nothing to read.
        }
        return { status: response.status };
    }
    const staged = new StagedRows(spec);
    const lines = [];
    let cleared = false;
    const write = async (force) => {
        if (!force && staged.pending < STAGE_BATCH_ROWS) return;
        const database = await databaseWhenIdle(request.fileName);
        // Synchronous from here to COMMIT: nothing else runs in this worker meanwhile.
        database.exec('BEGIN IMMEDIATE');
        try {
            if (!cleared) {
                for (const sql of spec.clear) database.exec(sql);
                cleared = true;
            }
            staged.flush((sql, bindings) => database.exec({ sql: sql, bind: bindings }));
            database.exec('COMMIT');
        } catch (error) {
            try {
                database.exec('ROLLBACK');
            } catch (ignored) {
                // Already rolled back.
            }
            throw error;
        }
    };
    const handle = (text) => {
        const line = text.endsWith('\r') ? text.slice(0, -1) : text;
        if (line.length === 0) return;
        let parsed = null;
        try {
            parsed = JSON.parse(line);
        } catch (unparsable) {
            // Kotlin reports it, as it always has.
        }
        const mapped = parsed === null ? null : rowArguments(spec, parsed);
        if (mapped) staged.add(mapped[0], mapped[1]);
        else lines.push(line);
    };
    const splitter = new LineSplitter();
    const decoder = new TextDecoder();
    const reader = response.body.getReader();
    for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        for (const text of splitter.push(decoder.decode(value, { stream: true }))) handle(text);
        await write(false);
    }
    for (const text of splitter.push(decoder.decode())) handle(text);
    handle(splitter.finish());
    await write(true);
    return { staged: staged.count, lines: lines };
}

/** The open database [fileName], once no transaction of the app's is open on it (checked every few ms). */
async function databaseWhenIdle(fileName) {
    for (;;) {
        let database = null;
        for (const [databaseId, name] of databaseFileNames) {
            if (name === fileName) database = databases.get(databaseId);
        }
        if (!database) throw new Error('The database ' + fileName + ' is not open');
        if (sqlite3.capi.sqlite3_get_autocommit(database.pointer) !== 0) return database;
        await new Promise((resolve) => setTimeout(resolve, 4));
    }
}

const handlers = {
    hikiReleased: releasedRequest,
    open: openRequest,
    prepare: prepareRequest,
    step: stepRequest,
    close: closeRequest,
    hikiFileNames: fileNamesRequest,
    hikiDeleteFile: deleteFileRequest,
    hikiPing: pingRequest,
    hikiUsePool: usePoolRequest,
    hikiRemovePool: removePoolRequest,
    hikiStageFeed: stageFeedRequest,
};

async function handleMessage(event) {
    const message = event.data;
    if (!message || message.data == null) return replyError(message && message.id, "Invalid request, missing 'data'.");
    currentPort = message.data.port || null;
    try {
        const handler = handlers[message.data.cmd];
        if (!handler) return replyError(message.id, "Invalid request, unknown command: '" + message.data.cmd + "'.");
        await handler(message.id, message.data);
    } finally {
        currentPort = null;
    }
}

// One request at a time, in arrival order, after the module has loaded.
let queue = sqlite3InitModule().then((instance) => { sqlite3 = instance; });
onmessage = (event) => {
    queue = queue.then(() => handleMessage(event)).catch((error) => {
        currentPort = (event.data && event.data.data && event.data.data.port) || null;
        replyError(event.data && event.data.id, error);
        currentPort = null;
    });
};
