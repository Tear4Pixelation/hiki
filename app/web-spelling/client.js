// The page's side of the spelling engine (SpellEngine.wasmJs.kt): which languages there are and in which state, and the
// workers which download and check. Nothing here fetches the engine or a language before `download` or `update`; only the
// small manifest (names and sizes) is read from the server once per start.
//
// A stored language is a record which names the engine and the data it was stored with, all by their content. It is
// checked with exactly those until `update` has written the next record, so languages of different versions work side by
// side, each with its own engine.
import { SpellingStore, isCurrent, missingFiles, transferBytes, versionOf, withInstallLock } from './store.js';

const MANIFEST_PATH = '/spelling/manifest.json';
const MANIFEST_FORMAT = 1;
/** After this many failed checks in a row a variant is left alone until `release`. */
const MAXIMUM_FAILURES = 3;

function startWorker() {
    return new Worker(new URL('./worker.js', import.meta.url), { type: 'module' });
}

/** Requests to one worker. A worker that fails or is ended answers its open requests with an error. */
class WorkerConnection {
    constructor(worker) {
        this.worker = worker;
        this.open = new Map(); // id → { resolve, reject, onProgress }
        this.nextId = 1;
        this.isRetired = false;
        worker.addEventListener('message', ({ data }) => {
            const request = this.open.get(data.id);
            if (!request) return;
            if ('progress' in data) return request.onProgress?.(data.progress);
            this.open.delete(data.id);
            if ('error' in data) request.reject(Object.assign(new Error(data.error), { outdated: data.outdated }));
            else request.resolve(data.result);
            if (this.isRetired) this.retire();
        });
        worker.addEventListener('error', (event) => this.end(new Error('the spelling worker failed: ' + (event.message || 'its script could not be loaded'))));
    }

    request(command, parameters, onProgress) {
        if (!this.worker) return Promise.reject(new Error('the spelling worker has ended'));
        return new Promise((resolve, reject) => {
            const id = this.nextId++;
            this.open.set(id, { resolve, reject, onProgress });
            this.worker.postMessage({ id, command, ...parameters });
        });
    }

    /** Ends the worker, which is the only way to give its memory back. */
    end(reason = new Error('the spelling worker was ended')) {
        this.worker?.terminate();
        this.worker = null;
        for (const request of this.open.values()) request.reject(reason);
        this.open.clear();
    }

    /** Ends the worker once its open requests are answered. */
    retire() {
        this.isRetired = true;
        if (this.open.size === 0) this.end();
    }
}

export class SpellingClient {
    /**
     * [onChange] is called whenever [languages], [states] or [updates] changed. A state is `{ state, bytes, fraction }` with
     * `state` one of "notDownloaded", "downloading", "ready", "failed"; `bytes` is what the download transfers, for "ready"
     * what this language took. [updates] has the ready languages with newer data on the server: `{ version, bytes, fraction,
     * hasFailed }`, `fraction` null while it isn't running. The other parameters are for tests.
     */
    constructor(onChange, { store = new SpellingStore(), createWorker = startWorker, fetchManifest = (...request) => fetch(...request), channel = openChannel() } = {}) {
        this.onChange = onChange;
        this.store = store;
        this.createWorker = createWorker;
        this.fetchManifest = fetchManifest;
        this.languages = [];
        this.states = {};
        this.updates = {};
        this.manifest = null;
        this.encoding = 'br';
        this.isManifestFresh = false;
        this.records = new Map(); // code → record, only usable ones
        this.downloads = new Map(); // code → { fraction, finished, connection, isStopped }, updates too
        this.failed = new Set();
        this.checkFailures = new Map(); // variant → count
        this.checker = null;
        this.channel = channel;
        // Another tab installed or removed something.
        channel?.addEventListener('message', () => {
            this.replaceChecker();
            this.refresh().catch(logFailure);
        });
        this.started = this.start().catch(logFailure);
    }

    async start() {
        // First what is stored: right at once, and all there is offline.
        this.manifest = await this.store.manifest();
        await this.refresh();
        await this.updateManifest();
    }

    /** The server's manifest. 404: this server has no spelling files; unreachable: the stored one stays. */
    async updateManifest() {
        try {
            const response = await this.fetchManifest(MANIFEST_PATH, { cache: 'no-cache', credentials: 'same-origin' });
            if (response.status !== 404 && !response.ok) return;
            const manifest = response.ok ? await response.json() : null;
            this.manifest = manifest?.format === MANIFEST_FORMAT ? manifest : null;
            // The files come with the same encoding as the manifest did, so this decides which sizes are the real ones.
            this.encoding = response.headers.get('Content-Encoding') === 'gzip' ? 'gzip' : 'br';
            this.isManifestFresh = this.manifest !== null;
        } catch (offline) {
            return;
        }
        await this.store.writeManifest(this.manifest).catch(logFailure);
        await this.refresh();
    }

    /** Reads what is stored (a browser may have evicted it, another tab changed it) and publishes the states. */
    async refresh() {
        const keys = await this.store.keys();
        const records = (await this.store.records()).filter((record) => this.store.isUsable(record, keys));
        this.records = new Map(records.map((record) => [record.code, record]));
        this.storedKeys = keys;
        this.publish();
    }

    publish() {
        const offered = this.manifest?.languages ?? [];
        const offeredCodes = new Set(offered.map((language) => language.code));
        // A stored language stays usable even if the server doesn't offer it (any more).
        const onlyStored = Array.from(this.records.values()).filter((record) => !offeredCodes.has(record.code));
        // The variants of a stored language are those of its own data, not of the newer one.
        this.languages = [...offered.map((language) => this.records.get(language.code) ?? language), ...onlyStored]
            .map(({ code, name, englishName, variants }) => ({ code, name, englishName, variants }))
            .sort((first, second) => first.englishName.localeCompare(second.englishName, 'en'));
        this.states = Object.fromEntries(this.languages.map(({ code }) => [code, this.stateOf(code)]));
        this.updates = Object.fromEntries(this.languages.flatMap(({ code }) => {
            const update = this.updateOf(code);
            return update ? [[code, update]] : [];
        }));
        this.onChange();
    }

    stateOf(code) {
        const record = this.records.get(code);
        // Also while its update is downloaded: the stored version stays in use.
        if (record) return { state: 'ready', bytes: transferBytes([record.tokenizer, record.rules], this.encoding), fraction: 1 };
        const download = this.downloads.get(code);
        if (download) return { state: 'downloading', bytes: 0, fraction: download.fraction };
        return { state: this.failed.has(code) ? 'failed' : 'notDownloaded', bytes: this.downloadBytes([code]), fraction: 0 };
    }

    /** The update for the stored language [code], or null. Unknown while the server can't be reached. */
    updateOf(code) {
        const record = this.records.get(code), offered = this.offered(code);
        if (!record || !offered || !this.isManifestFresh || isCurrent(record, this.manifest, offered)) return null;
        return {
            version: versionOf(this.manifest, offered), bytes: this.downloadBytes([code]),
            fraction: this.downloads.get(code)?.fraction ?? null, hasFailed: this.failed.has(code),
        };
    }

    /** What downloading or updating [codes] together transfers: the engine counts once. */
    downloadBytes(codes) {
        const files = codes.map((code) => this.offered(code)).filter(Boolean)
            .flatMap((language) => missingFiles(this.store, this.manifest, language, this.storedKeys));
        return transferBytes(Array.from(new Map(files.map((file) => [file.sha256, file])).values()), this.encoding);
    }

    offered(code) {
        return this.manifest?.languages.find((language) => language.code === code);
    }

    // region Downloading and removing

    /** Resolves to true once [code] is ready. A download that is running already is joined. */
    async download(code) {
        await this.started;
        return this.joinOrStart(code, () => this.records.has(code));
    }

    /**
     * Replaces the stored version of [code] by the server's, if that is newer; resolves to true once it is in use. Until
     * then, and if it fails or is cancelled, everything goes on with the stored version.
     */
    async update(code) {
        await this.started;
        return this.joinOrStart(code, () => this.records.has(code) && !this.updateOf(code));
    }

    async joinOrStart(code, isDone) {
        let running;
        while ((running = this.downloads.get(code))) {
            const isInstalled = await running.finished;
            if (!running.isStopped) return isInstalled;
        }
        return isDone() || this.startDownload(code);
    }

    startDownload(code) {
        const download = { fraction: 0, connection: null, isStopped: false };
        this.failed.delete(code);
        this.downloads.set(code, download);
        download.finished = this.runDownload(code, download);
        this.publish();
        return download.finished;
    }

    async runDownload(code, download) {
        let isInstalled = false;
        try {
            if (!this.isManifestFresh) await this.updateManifest();
            await this.install(code, download).catch(async (failure) => {
                // The server was updated since this page read its manifest.
                if (!failure.outdated) throw failure;
                await this.updateManifest();
                await this.install(code, download);
            });
            isInstalled = true;
            this.checkFailures.clear();
            this.replaceChecker();
            this.channel?.postMessage('changed');
        } catch (failure) {
            if (!download.isStopped) {
                logFailure(failure);
                this.failed.add(code);
            }
        } finally {
            this.downloads.delete(code);
            await this.refresh().catch(logFailure);
        }
        return isInstalled && this.records.has(code);
    }

    async install(code, download) {
        if (!this.offered(code)) throw new Error('the server does not offer ' + code);
        if (download.isStopped) throw new Error(code + ' was cancelled');
        download.connection = new WorkerConnection(this.createWorker());
        try {
            await download.connection.request('install', { manifest: this.manifest, encoding: this.encoding, code }, (fraction) => {
                download.fraction = fraction;
                this.publish();
            });
        } finally {
            download.connection.end();
        }
    }

    /** Stops the running download or update of [code]. What arrived whole stays for the next one. */
    async cancel(code) {
        await this.started;
        const download = this.downloads.get(code);
        if (!download) return;
        download.isStopped = true;
        // Ending the worker breaks off its transfer and frees its install lock.
        download.connection?.end();
        await download.finished;
    }

    async remove(code) {
        await this.cancel(code);
        this.failed.delete(code);
        this.replaceChecker();
        await withInstallLock(() => this.store.remove(code));
        this.channel?.postMessage('changed');
        await this.refresh();
    }

    // endregion

    // region Checking

    /** The engine's matches in [text] as JSON text; "[]" if the language of [code] ("en" or "en-GB") isn't ready. */
    async check(text, code) {
        await this.started;
        const record = this.records.get(code) ?? this.records.get(code.split('-')[0]);
        if (!record) return '[]';
        const variants = record.variants.map((candidate) => candidate.code);
        const variant = variants.includes(code) ? code : variants[0] ?? record.code;
        if ((this.checkFailures.get(variant) ?? 0) >= MAXIMUM_FAILURES) return '[]';
        try {
            const result = await this.checkConnection().request('check', { text, code: record.code, variant });
            this.checkFailures.delete(variant);
            if (result.missing) await this.refresh();
            if (result.isBloated) this.replaceChecker();
            return result.issues ?? '[]';
        } catch (failure) {
            // `release` ends the worker under its requests: not a failure of the language.
            if (failure !== RELEASED) {
                logFailure(failure);
                this.checkFailures.set(variant, (this.checkFailures.get(variant) ?? 0) + 1);
                await this.refresh().catch(logFailure);
            }
            return '[]';
        }
    }

    async detect(text, candidates) {
        await this.started;
        if (this.records.size === 0 || candidates.length === 0) return null;
        try {
            return await this.checkConnection().request('detect', { text, candidates });
        } catch (failure) {
            if (failure !== RELEASED) logFailure(failure);
            return null;
        }
    }

    checkConnection() {
        if (!this.checker?.worker) this.checker = new WorkerConnection(this.createWorker());
        return this.checker;
    }

    /** The next check starts a new worker, which reads what is stored then; the running checks still get their answer. */
    replaceChecker() {
        this.checker?.retire();
        this.checker = null;
    }

    /** Gives back all memory. */
    release() {
        this.checker?.end(RELEASED);
        this.checker = null;
        this.checkFailures.clear();
    }

    /** The WebAssembly memory of the loaded languages in bytes (0 without a worker), for the test page. */
    async memoryBytes() {
        return this.checker?.worker ? this.checker.request('memory', {}) : 0;
    }

    // endregion
}

const RELEASED = new Error('released');

function openChannel() {
    return typeof BroadcastChannel === 'undefined' ? null : new BroadcastChannel('hiki-spelling');
}

function logFailure(failure) {
    console.warn('Hiki: spelling: ' + failure);
}
