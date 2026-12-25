// What is stored on this device: the engine, the downloaded (packed) and the unpacked files of each language.
//
// Cache Storage, not OPFS: `put` commits a whole response or nothing, so a crash, a closed tab or a full disk never
// leaves half a file; tabs can read and write at once, where OPFS in Safari has only exclusive access handles; and the
// offline app itself already depends on it. The service worker and the loader touch only caches named `hiki-app-…` and
// `hiki-meta`, so an update or a recovery of the app leaves these files alone.
//
// Files are named by their content (sha-256), so two versions live side by side during an update. A language counts as
// stored once its record is written, which is the last step; everything no record names is deleted afterwards. The files
// hold no user data (docs/spellcheck.md "Web"), so signing out keeps them.

export const CACHE_NAME = 'hiki-spelling-1';
const PREFIX = '/__hiki-spelling/';
const MANIFEST_KEY = PREFIX + 'manifest';
const RECORD_PREFIX = PREFIX + 'language/';
const LOCK_NAME = 'hiki-spelling-install';

export async function sha256(bytes) {
    const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
    return Array.from(digest, (byte) => byte.toString(16).padStart(2, '0')).join('');
}

const fileKey = (file) => PREFIX + 'file/' + file.sha256;
const unpackedKeys = (record) => ({
    tokenizer: `${PREFIX}unpacked/${record.engine.sha256}/${record.tokenizer.sha256}`,
    rules: `${PREFIX}unpacked/${record.engine.sha256}/${record.rules.sha256}`,
});

/** What downloading [language] of [manifest] still transfers, given the stored [keys]. */
export function missingFiles(store, manifest, language, keys) {
    return [manifest.engine, language.tokenizer, language.rules].filter((file) => !store.hasFile(file, keys));
}

export function transferBytes(files, encoding) {
    return files.reduce((sum, file) => sum + (file.transfer[encoding] ?? file.transfer.br), 0);
}

export function isCurrent(record, manifest, language) {
    return isSameVersion(record, { engine: manifest.engine, tokenizer: language.tokenizer, rules: language.rules });
}

export function isSameVersion(first, second) {
    return ['engine', 'tokenizer', 'rules'].every((part) => first[part].sha256 === second[part].sha256);
}

/** Names what [manifest] offers for [language]; other languages' changes don't change it. */
export function versionOf(manifest, language) {
    return [manifest.engine, language.tokenizer, language.rules].map((file) => file.sha256.slice(0, 8)).join('-');
}

/** One install or removal at a time, over all tabs. */
export function withInstallLock(action) {
    return navigator.locks ? navigator.locks.request(LOCK_NAME, action) : action();
}

/**
 * A stored language: `{ code, name, englishName, variants, engine, tokenizer, rules }`, the last three as in the manifest
 * the language was downloaded with, and `keepsPacked` (the unpacked form didn't fit, so the downloaded files are used).
 */
export class SpellingStore {
    constructor(cacheStorage = globalThis.caches) {
        this.cacheStorage = cacheStorage;
    }

    open() {
        return this.cacheStorage.open(CACHE_NAME);
    }

    async keys() {
        return new Set((await (await this.open()).keys()).map((request) => new URL(request.url).pathname));
    }

    // region Records and the manifest

    async readJson(key) {
        const stored = await (await this.open()).match(key);
        try {
            return stored ? await stored.json() : null;
        } catch (unreadable) {
            return null;
        }
    }

    async writeJson(key, value) {
        await (await this.open()).put(key, new Response(JSON.stringify(value), { headers: { 'Content-Type': 'application/json' } }));
    }

    record(code) {
        return this.readJson(RECORD_PREFIX + code);
    }

    async records() {
        const recordKeys = Array.from(await this.keys()).filter((key) => key.startsWith(RECORD_PREFIX));
        return (await Promise.all(recordKeys.map((key) => this.readJson(key)))).filter((record) => record !== null);
    }

    manifest() {
        return this.readJson(MANIFEST_KEY);
    }

    async writeManifest(manifest) {
        if (manifest) await this.writeJson(MANIFEST_KEY, manifest);
        else await (await this.open()).delete(MANIFEST_KEY);
    }

    // endregion

    /** True if [record]'s language can be checked with what [keys] still has (a browser may have evicted some). */
    isUsable(record, keys) {
        const unpacked = unpackedKeys(record);
        return keys.has(fileKey(record.engine)) &&
            ((keys.has(unpacked.tokenizer) && keys.has(unpacked.rules)) || (keys.has(fileKey(record.tokenizer)) && keys.has(fileKey(record.rules))));
    }

    hasFile(file, keys) {
        return keys.has(fileKey(file));
    }

    async readBytes(key) {
        const stored = await (await this.open()).match(key);
        return stored ? new Uint8Array(await stored.arrayBuffer()) : null;
    }

    async writeBytes(key, bytes, digest) {
        const headers = { 'Content-Type': 'application/octet-stream', 'X-Hiki-Sha256': digest };
        await (await this.open()).put(key, new Response(bytes, { headers }));
    }

    readFile(file) {
        return this.readBytes(fileKey(file));
    }

    /** [bytes] were checked against [file]'s sha256 by the caller. */
    writeFile(file, bytes) {
        return this.writeBytes(fileKey(file), bytes, file.sha256);
    }

    async readBoth(keys) {
        const [tokenizer, rules] = await Promise.all([this.readBytes(keys.tokenizer), this.readBytes(keys.rules)]);
        return tokenizer && rules ? { tokenizer, rules } : null;
    }

    readPacked(record) {
        return this.readBoth({ tokenizer: fileKey(record.tokenizer), rules: fileKey(record.rules) });
    }

    readUnpacked(record) {
        return this.readBoth(unpackedKeys(record));
    }

    /** [part]: "tokenizer" or "rules". */
    async writeUnpacked(record, part, bytes) {
        await this.writeBytes(unpackedKeys(record)[part], bytes, await sha256(bytes));
    }

    async deleteUnpacked(record) {
        const keys = unpackedKeys(record);
        const cache = await this.open();
        await Promise.all([cache.delete(keys.tokenizer), cache.delete(keys.rules)]);
    }

    /**
     * After a failed load: deletes every file of [record] whose bytes are not the ones that were written, and returns
     * whether there was one. Intact files stay (there was just no memory).
     */
    async deleteIfDamaged(record) {
        const cache = await this.open();
        const unpacked = unpackedKeys(record);
        let foundDamage = false;
        for (const key of [fileKey(record.engine), fileKey(record.tokenizer), fileKey(record.rules), unpacked.tokenizer, unpacked.rules]) {
            const stored = await cache.match(key);
            if (!stored) continue;
            const isIntact = await stored.clone().arrayBuffer().then(sha256).then((digest) => digest === stored.headers.get('X-Hiki-Sha256'), () => false);
            if (isIntact) continue;
            await cache.delete(key);
            foundDamage = true;
        }
        return foundDamage;
    }

    writeRecord(record) {
        return this.writeJson(RECORD_PREFIX + record.code, record);
    }

    async remove(code) {
        await (await this.open()).delete(RECORD_PREFIX + code);
        await this.deleteUnused();
    }

    /** Deletes the files no record names: earlier versions, removed languages, a download that was given up. */
    async deleteUnused() {
        const cache = await this.open();
        const used = new Set([MANIFEST_KEY]);
        for (const record of await this.records()) {
            used.add(RECORD_PREFIX + record.code).add(fileKey(record.engine));
            if (record.keepsPacked) used.add(fileKey(record.tokenizer)).add(fileKey(record.rules));
            const unpacked = unpackedKeys(record);
            used.add(unpacked.tokenizer).add(unpacked.rules);
        }
        for (const key of await this.keys()) if (!used.has(key)) await cache.delete(key);
    }
}
