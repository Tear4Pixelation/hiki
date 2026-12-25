// Downloading a language and storing its unpacked form. Runs in a worker of its own which ends afterwards: unpacking
// needs far more memory than checking, and a WebAssembly memory never shrinks.
import { Engine } from './engine.js';
import { isCurrent, missingFiles, sha256, transferBytes, withInstallLock } from './store.js';

/** A download that gets no bytes for this long has failed (a network that reaches nothing). */
const STALL_MILLIS = 30_000;
/** The rest of the progress is unpacking. */
const DOWNLOAD_SHARE = 0.9;

/** The server has another version by now: the page fetches the manifest again and retries. */
export class OutdatedManifestError extends Error {}

/**
 * Downloads and stores the language [code] of [manifest]. The language's earlier version stays usable until the new
 * record is written. If the unpacked form can't be stored, the packed one is kept instead; throws if that doesn't fit
 * either, or the download fails. Files that arrived whole stay for the next attempt.
 */
export function install({ store, manifest, encoding, code, onProgress, fetchFile = fetch, compile = Engine.compile }) {
    return withInstallLock(async () => {
        const language = manifest.languages.find((candidate) => candidate.code === code);
        const stored = await store.record(code);
        const keys = await store.keys();
        // Another tab was faster.
        if (stored && isCurrent(stored, manifest, language) && store.isUsable(stored, keys)) return;

        try {
            await downloadAndStore();
        } catch (failure) {
            // No room: half a language must not fill the storage. After a broken connection it shortens the next attempt.
            if (failure?.name === 'QuotaExceededError') await store.deleteUnused();
            throw failure;
        }

        async function downloadAndStore() {
            const missing = missingFiles(store, manifest, language, keys);
            const total = transferBytes(missing, encoding);
            let transferred = 0;
            for (const file of missing) {
                const size = transferBytes([file], encoding);
                const bytes = await downloadFile(fetchFile, manifest.version, file, (decoded) => {
                    onProgress(DOWNLOAD_SHARE * Math.min(1, (transferred + size * decoded / file.bytes) / total));
                });
                await store.writeFile(file, bytes);
                transferred += size;
            }
            onProgress(DOWNLOAD_SHARE);

            const { name, englishName, variants, tokenizer, rules } = language;
            const record = { code, name, englishName, variants, engine: manifest.engine, tokenizer, rules, keepsPacked: false };
            const isUnpacked = await storeUnpacked(store, record, compile);
            try {
                await store.writeRecord({ ...record, keepsPacked: !isUnpacked });
            } catch (failure) {
                // The unpacked form took the last bytes.
                if (!isUnpacked) throw failure;
                await store.deleteUnpacked(record);
                await store.writeRecord({ ...record, keepsPacked: true });
            }
            await store.deleteUnused();
            onProgress(1);
        }
    });
}

/** False if the unpacked form doesn't fit; throws if the engine can't read the files. */
async function storeUnpacked(store, record, compile) {
    const engine = await compile(await store.readFile(record.engine));
    const packed = await store.readPacked(record);
    for (const [i, part] of ['tokenizer', 'rules'].entries()) {
        const bytes = engine.unpack(packed[part], i);
        try {
            await store.writeUnpacked(record, part, bytes);
        } catch (failure) {
            // Storage full, most likely: checking works from the packed form, only slower to start.
            console.warn('Hiki: the spelling data of ' + record.code + ' is kept packed: ' + failure);
            await store.deleteUnpacked(record);
            return false;
        }
    }
    return true;
}

async function downloadFile(fetchFile, version, file, onDecoded) {
    const abort = new AbortController();
    let stallTimer = null;
    const expectBytes = () => {
        clearTimeout(stallTimer);
        stallTimer = setTimeout(() => abort.abort(new Error('no answer')), STALL_MILLIS);
    };
    try {
        expectBytes();
        // Not into the HTTP cache: the file is stored here, and once is enough.
        const response = await fetchFile(`/spelling/${version}/${file.name}`, { cache: 'no-store', credentials: 'same-origin', signal: abort.signal });
        if (response.status === 404) throw new OutdatedManifestError(file.name + ' is not on the server');
        if (!response.ok) throw new Error(file.name + ' answered ' + response.status);
        const bytes = new Uint8Array(file.bytes);
        let received = 0;
        const reader = response.body.getReader();
        for (;;) {
            const { done, value } = await reader.read();
            if (done) break;
            if (received + value.length > file.bytes) throw new Error(file.name + ' is longer than the manifest says');
            bytes.set(value, received);
            received += value.length;
            expectBytes();
            onDecoded(received);
        }
        if (received !== file.bytes || (await sha256(bytes)) !== file.sha256) throw new Error(file.name + ' arrived damaged');
        return bytes;
    } finally {
        clearTimeout(stallTimer);
    }
}
