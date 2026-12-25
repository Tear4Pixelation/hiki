// Keeps the test page itself for offline use, like the app's service worker keeps the app: never the spelling files.
const PAGE_CACHE = 'spelling-test-page';
const PAGE = ['/', '/page.js', '/page.css', '/trusted-types.js', ...['client', 'engine', 'install', 'store', 'worker'].map((name) => `/web-spelling/${name}.js`)];
self.addEventListener('install', (event) => {
    self.skipWaiting();
    event.waitUntil(caches.open(PAGE_CACHE).then((cache) => cache.addAll(PAGE)));
});
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));
self.addEventListener('fetch', (event) => {
    const path = new URL(event.request.url).pathname;
    if (PAGE.includes(path)) event.respondWith(fetch(event.request).catch(() => caches.match(path, { cacheName: PAGE_CACHE })));
});
