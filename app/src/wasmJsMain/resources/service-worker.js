// The offline web app (docs/deploy.md "Offline web app"). Loaded by the generated sw.js
// (app/webpack.config.d/service-worker-manifest.js), which sets
// self.HIKI_BUILD = { version, development, files, lazyFiles, pageMarker }.
//
// Only the app page `/` and the build's own files are handled; everything else (the API, the sync socket, /login,
// /s/l/ links, admin pages) goes to the network as if there were no service worker. The user's data never passes
// through here: it lives in SQLite in OPFS, and sync has its own outbox.
//
// Production: one versioned cache holds every file of one build, served cache-first, so the app starts offline and
// never mixes files of two builds (index.html's `integrity` would refuse them). `/` still asks the server first, so
// its session check holds online (signed out → its redirect to /login); the page itself comes from the cache.
// `lazyFiles` (the colour emoji font) are not precached: fetched and put into the build's cache on first use.
// Nothing goes into a build's cache unless it is that build's: every file is checked against the manifest's hash, the
// page against `pageMarker` (a server whose directory was rewritten during an install had left a page of one build and
// a hiki.js of another in one cache, refused by the page's SRI at every start: docs/update-flow.md §4.6).
// A new build installs in the background and waits; hiki-loader.js switches to it at the next start (before the app
// loads), or when the user picks Reload on "A new version of Hiki is ready", or when the tab is next hidden.
// docs/update-flow.md §4.2: an install copies the files whose hash didn't change from the running build's cache and
// downloads only the others, telling the pages its progress (`hiki-install-progress`, `hiki-install-failed`).
//
// Tabs still on the previous build: a tab waiting to reload onto the new build (it reloads only when hidden) keeps
// running the old build's code, which may still load files late (another font theme, a lazy chunk; the bundle's names
// aren't content-hashed). So activation keeps the previous build's cache for every client (tab or worker) alive at
// that moment and serves those clients from it; the cache goes once none of them is left (`legacy` below, persisted
// in the `hiki-meta` cache: a service worker can be stopped and started at any time).
// Development (the webpack dev server): network-first; the cache is only the offline fallback.

const build = self.HIKI_BUILD;
const cacheName = 'hiki-app-' + build.version;
const pagePath = '/';
const buildPaths = new Set(build.files.map((file) => '/' + file));
const lazyPaths = new Set((build.lazyFiles || []).map((file) => '/' + file));
const metaCacheName = 'hiki-meta';
const metaPath = '/__hiki-service-worker-meta';
// At most one check for gone legacy clients per this many ms (it lists every client).
const PRUNE_INTERVAL_MILLIS = 10 * 1000;

// The build's file hashes, kept in its own cache (never served: not a build path), so the next build can tell which
// files it can copy instead of downloading them (docs/update-flow.md §4.2).
const hashesPath = '/__hiki-build-hashes';
// Files downloaded at once during an install; the two big .wasm modules dominate anyway.
const INSTALL_PARALLEL_DOWNLOADS = 4;
// A downloaded file that isn't this build's (its hash differs from the manifest's: the server's directory is being
// rewritten, a rebuild in place) is downloaded again after this long, this many times in all; then the install fails
// and the next update check tries again. Never cached: a build's cache holds only its own files, or the page's SRI
// refuses hiki.js at every start (docs/update-flow.md §4.6).
const MISMATCH_RETRY_MILLIS = 3000;
const DOWNLOAD_ATTEMPTS = 2;
// At most one progress message per this many ms (hiki-loader.js draws it).
const PROGRESS_INTERVAL_MILLIS = 100;

self.addEventListener('install', (event) => {
    event.waitUntil((async () => {
        const cache = await caches.open(cacheName);
        try {
            await precache(cache);
            await cache.put(pagePath, await fetchOwnPage());
            await cache.put(hashesPath, new Response(JSON.stringify(build.hashes || {}), { headers: { 'Content-Type': 'application/json' } }));
            // Another worker's clean-up may have deleted this cache meanwhile (the Cache object still takes puts then).
            if (!(await caches.has(cacheName)) || !(await caches.match(pagePath, { cacheName: cacheName }))) {
                throw new Error('Hiki: the cache of build ' + build.version + ' was removed during its install');
            }
        } catch (failure) {
            // A failed install (signed out, offline, another build on the server) leaves no half-filled cache.
            await caches.delete(cacheName);
            await tellClients({ type: 'hiki-install-failed', version: build.version });
            throw failure;
        }
        await tellClients({ type: 'hiki-install-progress', version: build.version, loaded: -1, total: -1, done: true });
        if (build.development) await self.skipWaiting();
    })());
});

/**
 * Every file of this build into [cache]: the ones whose hash equals the running build's are copied from its cache, the
 * others downloaded ('reload' bypasses the HTTP cache, so nothing stale is precached), counting the decoded bytes
 * against the build's `sizes` and telling the pages (hiki-loader.js: the loading screen's bar, the update toast).
 * Every file is checked against the manifest's hash before it is cached, copied ones too (a cache filled by an earlier
 * worker without this check may hold another build's file).
 */
async function precache(cache) {
    const previous = await previousBuildCache();
    const previousHashes = previous ? await readHashes(previous) : {};
    const hashes = build.hashes || {};
    const sizes = build.sizes || {};
    const toDownload = [];
    for (const file of build.files) {
        const copied = hashes[file] && previousHashes[file] === hashes[file] ? await previous.match('/' + file) : null;
        if (copied && (await hasBuildHash(file, copied.clone()))) await cache.put('/' + file, copied);
        else toDownload.push(file);
    }
    const total = toDownload.reduce((sum, file) => sum + (sizes[file] || 0), 0);
    const progress = { loaded: 0, total: total, lastSent: 0 };
    const report = (force) => {
        const now = Date.now();
        if (!force && now - progress.lastSent < PROGRESS_INTERVAL_MILLIS) return;
        progress.lastSent = now;
        tellClients({ type: 'hiki-install-progress', version: build.version, loaded: Math.min(progress.loaded, total), total: total });
    };
    report(true);
    const queue = toDownload.slice();
    const worker = async () => {
        while (queue.length > 0) {
            const file = queue.shift();
            await cache.put('/' + file, await downloadVerified(file, progress, report));
        }
    };
    await Promise.all(Array.from({ length: Math.min(INSTALL_PARALLEL_DOWNLOADS, queue.length) }, worker));
    report(true);
}

/** [file] from the server, checked against the manifest's hash (downloaded again once if it isn't this build's). */
async function downloadVerified(file, progress, report) {
    for (let attempt = 1; ; attempt++) {
        const response = await downloadCounting(file, progress, report);
        const body = await response.clone().arrayBuffer();
        if (await bytesHaveBuildHash(file, body)) return response;
        progress.loaded -= body.byteLength;
        if (attempt >= DOWNLOAD_ATTEMPTS) {
            throw new Error('Hiki: the server\'s ' + file + ' is not the one of build ' + build.version + ' (is the server being updated?)');
        }
        await new Promise((resolve) => setTimeout(resolve, MISMATCH_RETRY_MILLIS));
    }
}

/** True if [response]'s body is [file] of this build (its sha-256 starts with the manifest's hash), or none is known. */
async function hasBuildHash(file, response) {
    const expected = build.hashes && build.hashes[file];
    if (!expected) return true;
    try {
        return await bytesHaveBuildHash(file, await response.arrayBuffer());
    } catch (unreadable) {
        return false;
    }
}

async function bytesHaveBuildHash(file, bytes) {
    const expected = build.hashes && build.hashes[file];
    if (!expected) return true;
    const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
    let hex = '';
    for (let i = 0; i < expected.length / 2; i++) hex += digest[i].toString(16).padStart(2, '0');
    return hex === expected;
}

/** [file] from the server as a cacheable response, adding its decoded bytes to [progress] as they arrive. */
async function downloadCounting(file, progress, report) {
    const response = await fetch(new Request(file, { cache: 'reload' }));
    if (!response.ok) throw new Error('Hiki: ' + file + ' answered ' + response.status);
    if (!response.body) {
        const blob = await response.blob();
        progress.loaded += blob.size;
        report(false);
        return new Response(blob, { status: response.status, statusText: response.statusText, headers: storedHeaders(response.headers) });
    }
    const reader = response.body.getReader();
    const chunks = [];
    for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        chunks.push(value);
        progress.loaded += value.byteLength;
        report(false);
    }
    return new Response(new Blob(chunks), { status: response.status, statusText: response.statusText, headers: storedHeaders(response.headers) });
}

/** The headers kept with a re-made response: the body is decoded now, so no encoding or length of the wire's. */
function storedHeaders(headers) {
    const kept = new Headers(headers);
    kept.delete('content-encoding');
    kept.delete('content-length');
    return kept;
}

/** The cache of the build that is active now (another one than this), to copy unchanged files from; null if none. */
async function previousBuildCache() {
    const current = await readMeta();
    const name = current.active && current.active !== cacheName ? current.active : null;
    if (!name || !(await caches.has(name))) return null;
    return caches.open(name);
}

async function readHashes(cache) {
    try {
        const stored = await cache.match(hashesPath);
        const value = stored ? await stored.json() : null;
        return value && typeof value === 'object' ? value : {};
    } catch (unreadable) {
        return {};
    }
}

/** Posts [message] to every page of this origin, controlled or not (a first visit's page isn't yet). */
async function tellClients(message) {
    try {
        const clients = await self.clients.matchAll({ includeUncontrolled: true, type: 'window' });
        for (const client of clients) client.postMessage(message);
    } catch (unavailable) {
        // Progress is a courtesy: never fail an install over it.
    }
}

/**
 * The app page of this build for the cache. Throws (so the install fails, and is tried again at the next start)
 * unless the server answered with the page itself, not a redirect to /login, and with this build's hiki.js.
 */
async function fetchOwnPage() {
    const response = await fetch(pagePath, { cache: 'reload', credentials: 'same-origin', redirect: 'manual' });
    if (response.status !== 200 || response.type !== 'basic') throw new Error('Hiki: the app page is not available (' + response.status + ')');
    if (build.pageMarker && !(await response.clone().text()).includes(build.pageMarker)) {
        throw new Error('Hiki: the server has a different build than this service worker');
    }
    return response;
}

// region Clients of earlier builds

/**
 * `{ active, legacy }`: the cache of the build that was activated last, and for each client still running an earlier
 * build (its id) the cache it is served from. Read from `hiki-meta`, kept in memory while this worker runs.
 */
let meta = null;
let lastPrune = 0;
// Chromium hands the tabs the new controller, and their fetches, before `activate` has even started: a file request
// waits until the record names this build (the end of `activate`), or it would miss its tab's earlier build (found by
// the headless test, see deploy.md). At most ACTIVATION_WAIT_MILLIS: then this build's files, as before.
let markActivated = null;
const activated = new Promise((resolve) => { markActivated = resolve; });
const ACTIVATION_WAIT_MILLIS = 5000;

async function activatedMeta() {
    const current = await readMeta();
    if (current.active === cacheName) return current;
    await Promise.race([activated, new Promise((resolve) => setTimeout(resolve, ACTIVATION_WAIT_MILLIS))]);
    return readMeta();
}

async function readMeta() {
    if (meta) return meta;
    try {
        const stored = await caches.match(metaPath, { cacheName: metaCacheName });
        meta = stored ? await stored.json() : null;
    } catch (unreadable) {
        meta = null;
    }
    if (!meta || typeof meta !== 'object') meta = { active: null, legacy: {} };
    if (!meta.legacy || typeof meta.legacy !== 'object') meta.legacy = {};
    return meta;
}

async function writeMeta(next) {
    meta = next;
    const cache = await caches.open(metaCacheName);
    await cache.put(metaPath, new Response(JSON.stringify(next), { headers: { 'Content-Type': 'application/json' } }));
}

/**
 * Deletes the build caches neither this build nor a legacy client uses: of [candidates] only, or every one (at
 * activation). The running build's clean-up passes its dropped legacy caches: any other one may be a newer build's
 * that is installing or waiting right now.
 */
async function deleteUnusedCaches(current, candidates) {
    const used = new Set([cacheName, ...Object.values(current.legacy)]);
    const cacheNames = candidates || (await caches.keys());
    await Promise.all(cacheNames.filter((name) => name.startsWith('hiki-app-') && !used.has(name)).map((name) => caches.delete(name)));
}

/** Forgets legacy clients that are gone (reloaded onto this build, closed) and deletes the caches only they used. */
async function pruneLegacy() {
    const current = await readMeta();
    if (Object.keys(current.legacy).length === 0) return;
    const alive = new Set((await self.clients.matchAll({ includeUncontrolled: true, type: 'all' })).map((client) => client.id));
    const legacy = {};
    const dropped = [];
    for (const [clientId, name] of Object.entries(current.legacy)) {
        if (alive.has(clientId)) legacy[clientId] = name;
        else dropped.push(name);
    }
    if (dropped.length === 0) return;
    const next = { active: current.active, legacy: legacy };
    await writeMeta(next);
    await deleteUnusedCaches(next, dropped);
}

function pruneSoon(event) {
    if (!meta || Object.keys(meta.legacy).length === 0) return;
    const now = Date.now();
    if (now - lastPrune < PRUNE_INTERVAL_MILLIS) return;
    lastPrune = now;
    event.waitUntil(pruneLegacy().catch(() => {}));
}

// endregion

self.addEventListener('activate', (event) => {
    event.waitUntil((async () => {
        const previousMeta = await readMeta();
        const cacheNames = await caches.keys();
        const otherBuilds = cacheNames.filter((name) => name.startsWith('hiki-app-') && name !== cacheName);
        // The build every client alive now runs, unless it was mapped to an even earlier one already. Without a record
        // (a worker from before this rule) the one other build cache, if there is exactly one.
        let previous = previousMeta.active && previousMeta.active !== cacheName ? previousMeta.active : null;
        if (!previousMeta.active && otherBuilds.length === 1) previous = otherBuilds[0];
        if (previous && !otherBuilds.includes(previous)) previous = null;
        const legacy = {};
        if (!build.development) {
            const clients = await self.clients.matchAll({ includeUncontrolled: true, type: 'all' });
            for (const client of clients) {
                const earlier = previousMeta.legacy[client.id];
                if (earlier && earlier !== cacheName && otherBuilds.includes(earlier)) legacy[client.id] = earlier;
                else if (previous) legacy[client.id] = previous;
            }
        }
        const next = { active: cacheName, legacy: legacy };
        await writeMeta(next);
        markActivated();
        await deleteUnusedCaches(next);
        await self.clients.claim();
    })().finally(() => markActivated()));
});

self.addEventListener('message', (event) => {
    if (event.data === 'skipWaiting') self.skipWaiting();
});

self.addEventListener('fetch', (event) => {
    const request = event.request;
    if (request.method !== 'GET') return;
    const url = new URL(request.url);
    if (url.origin !== self.location.origin) return;
    if (url.pathname === pagePath && request.mode === 'navigate') {
        event.respondWith(build.development ? networkFirst(request, pagePath) : appPage(request));
    } else if (buildPaths.has(url.pathname) || lazyPaths.has(url.pathname)) {
        if (build.development) {
            event.respondWith(networkFirst(request, url.pathname));
        } else {
            event.respondWith(buildFile(request, url.pathname, event.clientId));
            pruneSoon(event);
        }
    }
});

/**
 * A file of a build: from the cache of the build the requesting client runs (an earlier one for a tab that hasn't
 * reloaded yet), else this build's, cache-first. A lazy file goes into the cache on first use; so does a precached
 * file the cache lost (its cache was cleared, or a page's recovery unregistered this worker, hiki-loader.js) — only if
 * it is this build's file (its hash), so the cache never holds another build's.
 */
async function buildFile(request, path, clientId) {
    const current = await activatedMeta();
    const earlier = clientId ? current.legacy[clientId] : null;
    if (earlier) {
        const cached = await caches.match(path, { cacheName: earlier });
        // Not in the earlier cache (a lazy file it never used): the server's, the best there is.
        return cached || fetch(request);
    }
    const cached = await caches.match(path, { cacheName: cacheName });
    if (cached) return cached;
    const response = await fetch(request);
    if (response.ok && response.type === 'basic' && (await hasBuildHash(path.slice(1), response.clone()))) {
        const cache = await caches.open(cacheName);
        await cache.put(path, response.clone());
    }
    return response;
}

/**
 * `/`: the server decides first (its session check: a redirect to /login goes to the browser as it is). When it
 * serves the page, or doesn't answer (offline, or a 5xx while the server is down), the page of this build comes
 * from the cache, matching the cached files. Without it in the cache (see buildFile): the server's page, cached if it
 * is this build's.
 */
async function appPage(request) {
    const cached = await caches.match(pagePath, { cacheName: cacheName });
    let response = null;
    try {
        // With the page in the cache, a server that doesn't answer within PAGE_NETWORK_WAIT_MILLIS counts as offline
        // (docs/web-load-perf.md: a network that reaches nothing held the start for the browser's own timeout, a
        // minute or more). The app still learns a signed-out session from its own `/me`.
        response = cached ? await answerWithin(fetch(request), PAGE_NETWORK_WAIT_MILLIS) : await fetch(request);
    } catch (offline) {
        // No answer: the cached page below.
    }
    if (response && response.status < 500 && response.status !== 200) return response;
    if (cached) return cached;
    if (response && response.status === 200 && response.type === 'basic' && build.pageMarker &&
        (await response.clone().text()).includes(build.pageMarker)) {
        const cache = await caches.open(cacheName);
        await cache.put(pagePath, response.clone());
    }
    return response || Response.error();
}

/** How long `/` waits for the server when the page is cached (it answers in milliseconds when reachable). */
const PAGE_NETWORK_WAIT_MILLIS = 3000;

/** [promise]'s value, or null if it hasn't settled after [millis] (a rejection still rejects). */
function answerWithin(promise, millis) {
    return new Promise((resolve, reject) => {
        const timer = setTimeout(() => resolve(null), millis);
        promise.then((value) => { clearTimeout(timer); resolve(value); }, (failure) => { clearTimeout(timer); reject(failure); });
    });
}

async function networkFirst(request, path) {
    const cache = await caches.open(cacheName);
    try {
        const response = await fetch(request);
        if (response.ok && response.type === 'basic') await cache.put(path, response.clone());
        return response;
    } catch (error) {
        const cached = await cache.match(path);
        if (cached) return cached;
        throw error;
    }
}
