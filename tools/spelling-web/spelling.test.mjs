// The logic around the spelling engine (app/web-spelling), with a fake engine, cache and server:
//   node --test hiki/tools/spelling-web/spelling.test.mjs
// browser_test.py runs the real engine in real browsers.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { test } from 'node:test';
import { SpellingClient } from '../../app/web-spelling/client.js';
import { LoadedLanguages } from '../../app/web-spelling/engine.js';
import { OutdatedManifestError, install } from '../../app/web-spelling/install.js';
import { SpellingStore } from '../../app/web-spelling/store.js';

// region Fakes

/** Cache Storage over a Map; `put` is all or nothing, and fails once more than [quota] bytes would be stored. */
class FakeCacheStorage {
    constructor() {
        this.entries = new Map();
        this.quota = Infinity;
    }

    async open() {
        const { entries } = this;
        const address = (key) => new URL(key, 'https://hiki.example').href;
        return {
            put: async (key, response) => {
                const bytes = new Uint8Array(await response.arrayBuffer());
                const others = Array.from(entries).reduce((sum, [other, entry]) => sum + (other === address(key) ? 0 : entry.bytes.length), 0);
                if (others + bytes.length > this.quota) throw new DOMException('full', 'QuotaExceededError');
                entries.set(address(key), { bytes, headers: new Headers(response.headers) });
            },
            match: async (key) => {
                const entry = entries.get(address(key));
                return entry && new Response(entry.bytes, { headers: entry.headers });
            },
            keys: async () => Array.from(entries.keys(), (url) => ({ url })),
            delete: async (key) => entries.delete(address(key)),
        };
    }

    keysContaining(text) {
        return Array.from(this.entries.keys()).filter((key) => key.includes(text));
    }
}

const encode = (text) => new TextEncoder().encode(text);
const decode = (bytes) => new TextDecoder().decode(bytes);

/**
 * Loads "packed …" and "unpacked …" files, but only those made for its own version, like a real engine whose format
 * changed. Finds one "mistake" which names the loaded variant and form, from version 2 on also the version.
 */
class FakeEngine {
    static compiled = 0;

    constructor(version) {
        this.version = version;
        this.checkers = new Map();
        this.nextChecker = 1;
        this.memoryBytes = 50e6;
    }

    static async compile(bytes) {
        const [, version] = /^engine (\d+)$/.exec(decode(bytes));
        FakeEngine.compiled++;
        return new FakeEngine(version);
    }

    canRead(file) {
        return decode(file).endsWith(' for engine ' + this.version);
    }

    load(tokenizer, rules, variant) {
        const [form] = decode(rules).split(' ');
        if (form !== 'packed' && form !== 'unpacked') return 0;
        if (!this.canRead(tokenizer) || !this.canRead(rules)) return 0;
        this.checkers.set(this.nextChecker, { form, variant });
        this.memoryBytes += 25e6;
        return this.nextChecker++;
    }

    unload(checker) {
        assert.ok(this.checkers.delete(checker));
    }

    check(checker, text) {
        if (text === 'trap') throw new WebAssembly.RuntimeError('unreachable');
        const { form, variant } = this.checkers.get(checker);
        return JSON.stringify([this.version === '1' ? { variant, form } : { variant, form, engine: this.version }]);
    }

    unpack(file, part) {
        assert.match(decode(file), part === 0 ? /^packed tokenizer/ : /^packed rules/);
        if (!this.canRead(file)) throw new Error('the engine can not read the language');
        return encode('un' + decode(file));
    }

    detect(text, candidates) {
        return candidates[0];
    }
}

function fakeFile(name, content) {
    const bytes = encode(content);
    return { name, content: bytes, sha256: createHash('sha256').update(bytes).digest('hex'), bytes: bytes.length, transfer: { br: 10, gzip: 20 } };
}

/** A server's files. [generation] changes the German rules, [engine] the engine and with it the format of all data. */
function release({ version = 'v1', generation = 1, engine = 1 } = {}) {
    const language = (code, englishName, variants, generationOfRules) => ({
        code, name: englishName, englishName, variants: variants.map((variant) => ({ code: variant, englishName: variant })),
        tokenizer: fakeFile(code + '_tokenizer.bin', `packed tokenizer ${code} for engine ${engine}`),
        rules: fakeFile(code + '_rules.bin', `packed rules ${code} ${generationOfRules} for engine ${engine}`),
    });
    return {
        format: 1, version, engine: fakeFile('engine.wasm', 'engine ' + engine),
        languages: [language('en', 'English', ['en-US', 'en-GB'], 1), language('de', 'German', [], generation), language('it', 'Italian', [], 1)],
    };
}

/** `fetch` of a release's files and manifest; records every address. */
function fakeServer(initialRelease) {
    const server = { release: initialRelease, requests: [], fails: false, damaged: false, encoding: 'br', holds: () => false, held: [] };
    server.fetch = async (address) => {
        server.requests.push(address);
        if (server.holds(address)) await new Promise((answer) => server.held.push(answer));
        if (server.fails) throw new TypeError('offline');
        if (!server.release) return new Response('', { status: 404 });
        const headers = { 'Content-Encoding': server.encoding };
        if (address === '/spelling/manifest.json') return new Response(JSON.stringify(server.release), { headers });
        const [, , version, name] = address.split('/');
        const files = [server.release.engine, ...server.release.languages.flatMap((language) => [language.tokenizer, language.rules])];
        const file = files.find((candidate) => candidate.name === name);
        if (version !== server.release.version || !file) return new Response('', { status: 404 });
        return new Response(server.damaged ? file.content.map((byte) => byte ^ 1) : file.content, { headers });
    };
    /** Resolves once a request waits because of `holds`. */
    server.holding = async () => {
        while (server.held.length === 0) await new Promise((resolve) => setImmediate(resolve));
    };
    server.goOn = () => {
        server.holds = () => false;
        server.held.splice(0).forEach((answer) => answer());
    };
    server.fileRequests = () => server.requests.filter((address) => address !== '/spelling/manifest.json');
    return server;
}

/** worker.js without a thread: the same commands on the fake engine. */
function fakeWorkers(cacheStorage, server) {
    const workers = { alive: 0, started: 0 };
    workers.create = () => {
        const store = new SpellingStore(cacheStorage);
        const languages = new LoadedLanguages(store, FakeEngine.compile);
        const listeners = [];
        let isAlive = true;
        workers.alive++;
        workers.started++;
        // An ended worker does nothing more; its running request breaks off, which frees its lock like in a browser.
        let breakOff;
        const ended = new Promise((resolve, reject) => { breakOff = () => reject(new Error('the worker was ended')); });
        ended.catch(() => {});
        const fetchFile = (address) => {
            if (!isAlive) throw new Error('the worker was ended');
            return Promise.race([server.fetch(address), ended]);
        };
        const answer = (data) => isAlive && listeners.forEach((listener) => listener({ data }));
        const commands = {
            check: ({ text, code, variant }) => languages.check(text, code, variant),
            detect: ({ text, candidates }) => languages.detect(text, candidates),
            install: ({ id, ...request }) => install({
                store, ...request, onProgress: (progress) => answer({ id, progress }), fetchFile, compile: FakeEngine.compile,
            }),
        };
        let previous = Promise.resolve();
        return {
            addEventListener: (type, listener) => type === 'message' && listeners.push(listener),
            postMessage: (request) => {
                previous = previous.then(() => commands[request.command](request)).then(
                    (result) => answer({ id: request.id, result }),
                    (failure) => answer({ id: request.id, error: String(failure), outdated: failure instanceof OutdatedManifestError }),
                );
            },
            terminate: () => {
                if (isAlive) workers.alive--;
                isAlive = false;
                breakOff();
            },
        };
    };
    return workers;
}

function openTab({ cacheStorage = new FakeCacheStorage(), server = fakeServer(release()) } = {}) {
    const workers = fakeWorkers(cacheStorage, server);
    const history = [];
    const channel = Object.assign(new EventTarget(), { postMessage: () => { channel.posted++; }, posted: 0 });
    const client = new SpellingClient(() => history.push(structuredClone(client?.states ?? {})), {
        store: new SpellingStore(cacheStorage), createWorker: workers.create, fetchManifest: server.fetch, channel,
    });
    return { client, cacheStorage, server, workers, history, channel };
}

const found = async (client, text, code) => JSON.parse(await client.check(text, code));
const silently = async (context, action) => {
    context.mock.method(console, 'warn', () => {});
    return action();
};

// endregion

test('nothing but the manifest is fetched before a download', async () => {
    const { client, server, workers } = openTab();
    await client.started;
    assert.deepEqual(client.languages.map((language) => language.code), ['en', 'de', 'it']);
    assert.deepEqual(client.states.de, { state: 'notDownloaded', bytes: 30, fraction: 0 });
    assert.deepEqual(await found(client, 'text', 'de'), []);
    assert.equal(await client.detect('text', ['de']), null);
    assert.deepEqual(server.requests, ['/spelling/manifest.json']);
    assert.equal(workers.started, 0);
});

test('a download stores the unpacked form, and the engine is transferred once', async () => {
    const { client, server, workers, history, cacheStorage } = openTab();
    assert.equal(await client.download('de'), true);
    assert.deepEqual(client.states.de, { state: 'ready', bytes: 20, fraction: 1 }, 'its own size, without the engine');
    assert.equal(client.states.it.bytes, 20, 'the engine is there now');
    const fractions = history.map((states) => states.de).filter((state) => state?.state === 'downloading').map((state) => state.fraction);
    assert.ok(fractions.length > 2 && fractions.every((fraction, i) => i === 0 || fraction >= fractions[i - 1]));
    assert.equal(workers.alive, 0, 'the installing worker ended');
    assert.deepEqual(await found(client, 'text', 'de'), [{ variant: 'de', form: 'unpacked' }]);
    assert.equal(cacheStorage.keysContaining('/file/').length, 1, 'only the engine, not the packed files');
    assert.equal(await client.download('de'), true);
    assert.equal(server.fileRequests().length, 3);
});

test('the sizes are those of the encoding the server really sends', async () => {
    const server = fakeServer(release());
    server.encoding = 'gzip';
    const { client } = openTab({ server });
    await client.started;
    assert.equal(client.states.de.bytes, 60);
});

test('a second start needs no server', async () => {
    const first = openTab();
    await first.client.download('de');
    first.server.fails = true;
    const { client } = openTab({ cacheStorage: first.cacheStorage, server: first.server });
    await client.started;
    assert.equal(client.states.de.state, 'ready');
    assert.equal(client.states.it.state, 'notDownloaded');
    assert.deepEqual(await found(client, 'text', 'de'), [{ variant: 'de', form: 'unpacked' }]);
});

test('the variants share one download, the first one is the default', async () => {
    const { client, server } = openTab();
    await client.download('en');
    for (const [code, variant] of [['en', 'en-US'], ['en-GB', 'en-GB'], ['en-XX', 'en-US']]) {
        assert.deepEqual(await found(client, 'text', code), [{ variant, form: 'unpacked' }]);
    }
    assert.equal(server.fileRequests().length, 3);
});

test('at most two languages are loaded', async () => {
    const { client, cacheStorage } = openTab();
    for (const code of ['de', 'en', 'it']) await client.download(code);
    const languages = new LoadedLanguages(new SpellingStore(cacheStorage), FakeEngine.compile);
    FakeEngine.compiled = 0;
    for (const variant of ['de', 'en-US', 'de', 'it']) await languages.check('text', variant.split('-')[0], variant);
    assert.deepEqual(Array.from(languages.loaded.keys()), ['de', 'it']);
    assert.equal(FakeEngine.compiled, 1);
});

test('memory that grew with changes of language is given back', async () => {
    const { client, workers } = openTab();
    for (const code of ['de', 'en', 'it']) await client.download(code);
    const before = workers.started;
    for (const code of ['de', 'en', 'de']) assert.equal((await found(client, 'text', code)).length, 1);
    assert.equal(workers.started, before + 1);
    assert.equal((await found(client, 'text', 'it')).length, 1);
    assert.equal(workers.alive, 0, 'replaced after the answer');
    assert.equal((await found(client, 'text', 'it')).length, 1);
    assert.equal(workers.started, before + 2);
});

test('a full storage keeps the packed form, then fails', async (context) => {
    await silently(context, async () => {
        const measured = openTab();
        await measured.client.download('de');
        const [recordKey] = measured.cacheStorage.keysContaining('/language/de');
        const german = release().languages.find((language) => language.code === 'de');
        const size = [release().engine, german.tokenizer, german.rules, measured.cacheStorage.entries.get(recordKey)]
            .reduce((sum, file) => sum + (file.content ?? file.bytes).length, 0);

        const { client, cacheStorage } = openTab();
        await client.started;
        const before = Array.from(cacheStorage.entries.values()).reduce((sum, entry) => sum + entry.bytes.length, 0);
        // The packed files and the record fit, the unpacked form doesn't as well.
        cacheStorage.quota = before + size + 5;
        assert.equal(await client.download('de'), true);
        assert.deepEqual(await found(client, 'text', 'de'), [{ variant: 'de', form: 'packed' }]);

        await client.remove('de');
        cacheStorage.quota = before + 20;
        assert.equal(await client.download('de'), false);
        assert.equal(client.states.de.state, 'failed');
        assert.equal(cacheStorage.keysContaining('/file/').length, 0, 'what cannot be used does not fill the storage');
    });
});

test('a download that breaks off fails, and the next one continues', async (context) => {
    await silently(context, async () => {
        const server = fakeServer(release());
        const { fetch: working } = server;
        server.fetch = async (address) => {
            if (address.includes('rules')) throw new TypeError('offline');
            return working(address);
        };
        const broken = openTab({ server });
        assert.equal(await broken.client.download('de'), false);
        assert.deepEqual(broken.client.states.de, { state: 'failed', bytes: 10, fraction: 0 });
        const again = openTab({ cacheStorage: broken.cacheStorage });
        assert.equal(await again.client.download('de'), true);
        assert.equal(again.server.fileRequests().length, 1);
    });
});

test('files which are not the ones of the manifest are refused', async (context) => {
    await silently(context, async () => {
        const { client, server, cacheStorage } = openTab();
        server.damaged = true;
        assert.equal(await client.download('de'), false);
        assert.equal(client.states.de.state, 'failed');
        assert.equal(cacheStorage.keysContaining('/file/').length, 0);
    });
});

test('a server updated under an open tab: the manifest is read again', async () => {
    const { client, server } = openTab();
    await client.started;
    server.release = release({ version: 'v2', generation: 2 });
    assert.equal(await client.download('de'), true);
});

// region Updates

/** A tab whose [stored] languages were downloaded from version 1, on a server which has [next] now. */
async function openTabWithOldLanguages(stored, next) {
    const first = openTab();
    for (const code of stored) await first.client.download(code);
    const tab = openTab({ cacheStorage: first.cacheStorage, server: fakeServer(release(next)) });
    await tab.client.started;
    return tab;
}

const OLD = { form: 'unpacked' };
const NEW = { form: 'unpacked', engine: '2' };

test('new data is offered, and nothing is transferred without being asked', async () => {
    const { client, server } = await openTabWithOldLanguages(['de', 'it'], { version: 'v2', generation: 2 });
    for (let i = 0; i < 3; i++) assert.deepEqual(await found(client, 'text', 'de'), [{ variant: 'de', ...OLD }]);
    assert.equal(client.states.de.state, 'ready');
    const { version, ...offer } = client.updates.de;
    assert.deepEqual(offer, { bytes: 20, fraction: null, hasFailed: false }, 'the engine is the same');
    assert.match(version, /^[0-9a-f]{8}-[0-9a-f]{8}-[0-9a-f]{8}$/);
    assert.equal(client.updates.it, undefined, 'Italian did not change');
    assert.equal(await client.download('de'), true, 'it is there');
    assert.deepEqual(server.fileRequests(), []);
});

test('an offer keeps its version when only other languages change', async () => {
    const { client, cacheStorage } = await openTabWithOldLanguages(['it'], { version: 'v2', engine: 2 });
    const later = openTab({ cacheStorage, server: fakeServer(release({ version: 'v3', engine: 2, generation: 3 })) });
    await later.client.started;
    assert.equal(later.client.updates.it.version, client.updates.it.version);
    const newest = openTab({ cacheStorage, server: fakeServer(release({ version: 'v4', engine: 3 })) });
    await newest.client.started;
    assert.notEqual(newest.client.updates.it.version, client.updates.it.version);
});

test('offline there is no offer', async () => {
    const { cacheStorage, server } = await openTabWithOldLanguages(['de'], { version: 'v2', generation: 2 });
    server.fails = true;
    const { client } = openTab({ cacheStorage, server });
    await client.started;
    assert.equal(client.states.de.state, 'ready');
    assert.deepEqual(client.updates, {});
});

test('the old version is used with its own engine until the update is complete', async () => {
    const { client, server, cacheStorage, history } = await openTabWithOldLanguages(['de', 'it'], { version: 'v2', generation: 2, engine: 2 });
    assert.equal(client.updates.de.bytes, 30, 'with the new engine');
    server.holds = (address) => address.includes('rules');
    const update = client.update('de');
    await server.holding();
    assert.equal(client.states.de.state, 'ready');
    assert.ok(client.updates.de.fraction >= 0);
    // The new engine and half of the new language are stored. Also a new worker reads the old ones, all of them.
    for (let i = 0; i < 2; i++) {
        assert.deepEqual(await found(client, 'text', 'de'), [{ variant: 'de', ...OLD }]);
        client.release();
    }
    const otherTab = openTab({ cacheStorage, server });
    await otherTab.client.started;
    assert.deepEqual(await found(otherTab.client, 'text', 'de'), [{ variant: 'de', ...OLD }]);
    server.goOn();
    assert.equal(await update, true);
    assert.equal(client.updates.de, undefined);
    assert.ok(history.every((states) => (states.de?.state ?? 'ready') === 'ready'), 'never unusable');
    assert.deepEqual(await found(client, 'text', 'de'), [{ variant: 'de', ...NEW }]);
    // The other tab had the old version in memory, and takes the new one when it is told.
    assert.deepEqual(await found(otherTab.client, 'text', 'de'), [{ variant: 'de', ...OLD }]);
    otherTab.channel.dispatchEvent(new Event('message'));
    assert.deepEqual(await found(otherTab.client, 'text', 'de'), [{ variant: 'de', ...NEW }]);
});

test('languages of different versions work side by side, each with its engine', async () => {
    const { client, server, cacheStorage } = await openTabWithOldLanguages(['de', 'it'], { version: 'v2', engine: 2 });
    assert.equal(await client.update('de'), true);
    assert.equal(await client.download('en'), true);
    assert.equal(client.updates.it.bytes, 20, 'the new engine is there');
    const expected = { de: { variant: 'de', ...NEW }, it: { variant: 'it', ...OLD }, 'en-GB': { variant: 'en-GB', ...NEW } };
    for (const code of ['de', 'it', 'en-GB', 'de', 'it']) assert.deepEqual(await found(client, 'text', code), [expected[code]]);
    assert.equal(await client.detect('text', ['it']), 'it');
    assert.equal(cacheStorage.keysContaining('/file/').length, 2, 'both engines');
    // A third version: three engines at once.
    server.release = release({ version: 'v3', engine: 3 });
    const third = openTab({ cacheStorage, server });
    assert.equal(await third.client.update('en'), true);
    assert.equal((await found(third.client, 'text', 'en-US'))[0].engine, '3');
    assert.equal((await found(third.client, 'text', 'de'))[0].engine, '2');
    assert.deepEqual(await found(third.client, 'text', 'it'), [expected.it]);
    // Engines nothing uses any more go.
    for (const code of ['de', 'it']) assert.equal(await third.client.update(code), true);
    assert.equal(cacheStorage.keysContaining('/file/').length, 1);
    assert.equal(cacheStorage.keysContaining('/unpacked/').length, 6);
});

test('removing one language leaves the engine of another version', async () => {
    const { client } = await openTabWithOldLanguages(['de', 'it'], { version: 'v2', engine: 2 });
    await client.update('de');
    await client.remove('de');
    assert.deepEqual(await found(client, 'text', 'it'), [{ variant: 'it', ...OLD }]);
});

test('a failed or cancelled update leaves the old version working', async (context) => {
    await silently(context, async () => {
        const { client, server, cacheStorage } = await openTabWithOldLanguages(['de'], { version: 'v2', generation: 2, engine: 2 });
        server.damaged = true;
        assert.equal(await client.update('de'), false);
        assert.equal(client.updates.de.hasFailed, true);
        assert.equal(client.states.de.state, 'ready');
        assert.deepEqual(await found(client, 'text', 'de'), [{ variant: 'de', ...OLD }]);
        server.damaged = false;
        server.holds = (address) => address.includes('rules');
        const update = client.update('de');
        await server.holding();
        await client.cancel('de');
        assert.equal(await update, false);
        assert.equal(client.updates.de.hasFailed, false);
        assert.equal(client.updates.de.fraction, null);
        // As after a crash: a new start finds the old version whole, beside a part of the new one.
        const { client: restarted } = openTab({ cacheStorage, server });
        await restarted.started;
        assert.deepEqual(await found(restarted, 'text', 'de'), [{ variant: 'de', ...OLD }]);
        server.goOn();
        assert.equal(await restarted.update('de'), true);
        assert.deepEqual(await found(restarted, 'text', 'de'), [{ variant: 'de', ...NEW }]);
    });
});

test('an update which is stored while the old version is being loaded', async () => {
    const { client, cacheStorage } = await openTabWithOldLanguages(['de'], { version: 'v2', generation: 2, engine: 2 });
    const store = new SpellingStore(cacheStorage);
    const { readUnpacked } = store;
    store.readUnpacked = async (record) => {
        store.readUnpacked = readUnpacked;
        assert.equal(await client.update('de'), true);
        return readUnpacked.call(store, record);
    };
    const { issues } = await new LoadedLanguages(store, FakeEngine.compile).check('text', 'de', 'de');
    assert.deepEqual(JSON.parse(issues), [{ variant: 'de', ...NEW }]);
});

test('a stored language keeps its own variants until the update', async () => {
    const next = release({ version: 'v2', engine: 2 });
    next.languages.find(({ code }) => code === 'en').variants.push({ code: 'en-ZA', englishName: 'en-ZA' });
    const { client, server } = await openTabWithOldLanguages(['en'], {});
    server.release = next;
    await client.updateManifest();
    const variants = () => client.languages.find(({ code }) => code === 'en').variants.map(({ code }) => code);
    assert.deepEqual(variants(), ['en-US', 'en-GB']);
    await client.update('en');
    assert.deepEqual(variants(), ['en-US', 'en-GB', 'en-ZA']);
});

// endregion

test('the engine counts once in the size of several languages', async () => {
    const { client } = openTab();
    await client.started;
    assert.equal(client.downloadBytes(['de']), 30);
    assert.equal(client.downloadBytes(['de', 'en']), 50);
});

test('cancel stops the transfer, and the next download goes on from there', async () => {
    const { client, server, workers } = openTab();
    await client.started;
    server.holds = (address) => address.includes('de_rules');
    const download = client.download('de');
    const waiting = client.download('it');
    await server.holding();
    const again = client.cancel('de').then(() => client.states.de);
    assert.equal(await download, false);
    assert.deepEqual(await again, { state: 'notDownloaded', bytes: 10, fraction: 0 }, 'not a failure; the engine and the tokenizer are there');
    assert.equal(await waiting, true, 'the lock is free');
    assert.equal(workers.alive, 0);
    assert.equal(server.fileRequests().filter((address) => address.includes('de_rules')).length, 1);
    await client.cancel('de');
    server.goOn();
    assert.equal(await client.download('de'), true);
});

test('a download asked for while another one is being cancelled', async () => {
    const { client, server } = openTab();
    await client.started;
    server.holds = (address) => address.includes('de_rules');
    const first = client.download('de');
    await server.holding();
    server.holds = () => false;
    const cancelled = client.cancel('de');
    await Promise.resolve();
    const second = client.download('de');
    await cancelled;
    assert.deepEqual([await first, await second], [false, true]);
});

test('files evicted by the browser: not downloaded again', async () => {
    const first = openTab();
    await first.client.download('de');
    first.cacheStorage.entries.clear();
    // The open tab notices when it needs the files.
    assert.deepEqual(await found(first.client, 'text', 'de'), []);
    assert.equal(first.client.states.de.state, 'notDownloaded');
});

test('damaged stored files count as missing, intact ones stay', async (context) => {
    const { client, cacheStorage } = openTab();
    await client.download('de');
    client.release();
    const { load } = FakeEngine.prototype;
    FakeEngine.prototype.load = () => { throw new RangeError('no memory'); };
    await silently(context, async () => assert.deepEqual(await found(client, 'text', 'de'), []));
    FakeEngine.prototype.load = load;
    assert.equal((await found(client, 'text', 'de')).length, 1);
    const damage = () => {
        for (const key of cacheStorage.keysContaining('/unpacked/')) cacheStorage.entries.get(key).bytes = encode('nonsense');
        client.release();
    };
    damage();
    assert.deepEqual(await found(client, 'text', 'de'), []);
    assert.equal(client.states.de.state, 'notDownloaded');
});

test('two tabs: one install at a time, the other tab finds the files', async () => {
    const cacheStorage = new FakeCacheStorage();
    const server = fakeServer(release());
    const first = openTab({ cacheStorage, server });
    const second = openTab({ cacheStorage, server });
    assert.deepEqual(await Promise.all([first.client.download('de'), second.client.download('de')]), [true, true]);
    assert.equal(server.fileRequests().length, 3);
    await first.client.remove('de');
    assert.ok(first.channel.posted >= 2);
    second.channel.dispatchEvent(new Event('message'));
    assert.deepEqual(await found(second.client, 'text', 'de'), []);
    assert.equal(second.client.states.de.state, 'notDownloaded');
});

test('removing deletes the files and the memory, also during a download', async () => {
    const { client, cacheStorage, workers } = openTab();
    await client.download('de');
    await found(client, 'text', 'de');
    await client.remove('de');
    assert.equal(workers.alive, 0);
    assert.deepEqual(Array.from(cacheStorage.entries.keys()).map((key) => key.split('/').at(-1)), ['manifest']);
    assert.equal(client.states.de.state, 'notDownloaded');
    const download = client.download('de');
    await new Promise((resolve) => setImmediate(resolve));
    await client.remove('de');
    assert.equal(await download, false);
    assert.equal(client.states.de.state, 'notDownloaded');
});

test('release ends the worker; open checks answer empty and later ones start again', async () => {
    const { client, workers } = openTab();
    await client.download('de');
    const open = found(client, 'text', 'de');
    await new Promise((resolve) => setImmediate(resolve));
    client.release();
    await open;
    assert.equal(workers.alive, 0);
    assert.equal((await found(client, 'text', 'de')).length, 1);
});

test('a crashing check costs one answer, not the language', async (context) => {
    await silently(context, async () => {
        const { client } = openTab();
        await client.download('de');
        assert.deepEqual(await found(client, 'trap', 'de'), []);
        assert.equal((await found(client, 'text', 'de')).length, 1);
    });
});

test('a server without spelling files offers no languages', async (context) => {
    await silently(context, async () => {
        const { client } = openTab({ server: fakeServer(null) });
        await client.started;
        assert.deepEqual(client.languages, []);
        assert.equal(await client.download('de'), false);
    });
});
