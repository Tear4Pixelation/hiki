// Serves the spelling test page with the shipped worker (app/web-spelling), under the server's addresses, headers and
// Content-Security-Policy (server/.../SpellingRoutes.kt, WebAppRoutes.kt). Not part of the app.
//
//   node tools/spelling-web/test-server.mjs --spelling <package.mjs's --out> [--port 18820] [--https] [--rate 500]
//
// --rate sends the spelling files with that many KB/s, and prints when a browser broke one off.
//
// Service workers, Cache Storage and the hash functions need a secure page. On this computer http://localhost is one;
// an iPad needs --https: the address of this computer with a certificate made here (in build/spelling-test-certificate).
import { execFileSync } from 'node:child_process';
import { createReadStream, existsSync, mkdirSync, readFileSync, statSync } from 'node:fs';
import { createServer as createHttpServer } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import { networkInterfaces } from 'node:os';
import { dirname, join } from 'node:path';
import { Transform } from 'node:stream';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const here = dirname(fileURLToPath(import.meta.url));
const project = join(here, '../..');
const { values: options } = parseArgs({
    options: { spelling: { type: 'string' }, port: { type: 'string', default: '18820' }, https: { type: 'boolean', default: false }, rate: { type: 'string' } },
});
if (!options.spelling || !existsSync(join(options.spelling, 'manifest.json.br'))) throw new Error('--spelling: no manifest.json.br there (run package.mjs first)');

const policy = "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; connect-src 'self'; img-src 'self' blob:; " +
    "style-src 'self'; font-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
const contentTypes = { html: 'text/html; charset=utf-8', js: 'text/javascript; charset=utf-8', css: 'text/css; charset=utf-8', wasm: 'application/wasm', bin: 'application/octet-stream', json: 'application/json' };
const pageFiles = {
    '/': join(here, 'test-page/index.html'),
    '/page.js': join(here, 'test-page/page.js'),
    '/page.css': join(here, 'test-page/page.css'),
    '/offline.js': join(here, 'test-page/offline.js'),
    '/trusted-types.js': join(project, 'app/src/wasmJsMain/resources/trusted-types.js'),
    ...Object.fromEntries(['client.js', 'engine.js', 'install.js', 'store.js', 'worker.js'].map((name) => ['/web-spelling/' + name, join(project, 'app/web-spelling', name)])),
};

function answer(request, response) {
    const path = new URL(request.url, 'http://localhost').pathname;
    const headers = { 'X-Content-Type-Options': 'nosniff', 'Content-Security-Policy': policy };
    let file = pageFiles[path];
    const contentType = contentTypes[path === '/' ? 'html' : path.split('.').pop()];
    if (file) {
        headers['Cache-Control'] = 'no-cache';
        if (path === '/') headers['Content-Security-Policy'] += "; require-trusted-types-for 'script'; trusted-types default";
    } else if (/^\/spelling\/(manifest\.json|[0-9a-f]+\/[a-z_]+\.(wasm|bin))$/.test(path)) {
        const encoding = /\bbr\b/.test(request.headers['accept-encoding'] ?? '') ? 'br' : 'gzip';
        file = join(options.spelling, path.slice('/spelling/'.length)) + (encoding === 'br' ? '.br' : '.gz');
        headers['Content-Encoding'] = encoding;
        headers['Cache-Control'] = path.endsWith('.json') ? 'no-cache' : 'public, max-age=31536000, immutable';
        headers.Vary = 'Accept-Encoding';
    }
    if (!file || !existsSync(file)) {
        response.writeHead(404, { 'Cache-Control': 'no-store' }).end();
        return;
    }
    response.writeHead(200, { ...headers, 'Content-Type': contentType, 'Content-Length': statSync(file).size });
    if (!options.rate || !path.endsWith('.bin')) {
        createReadStream(file).pipe(response);
        return;
    }
    const chunkBytes = 16_384;
    const slowed = new Transform({ transform: (chunk, encoding, done) => setTimeout(() => done(null, chunk), chunk.length / Number(options.rate)) });
    response.on('close', () => response.writableFinished || console.log('broken off ' + path));
    createReadStream(file, { highWaterMark: chunkBytes }).pipe(slowed).pipe(response);
}

function certificate(addresses) {
    const directory = join(project, 'build/spelling-test-certificate');
    mkdirSync(directory, { recursive: true, mode: 0o700 });
    const key = join(directory, 'key.pem');
    const cert = join(directory, 'certificate.pem');
    const names = ['DNS:localhost', ...addresses.map((address) => 'IP:' + address)].join(',');
    // iOS accepts at most 825 days, and only with these extensions.
    execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '90', '-subj', '/CN=Hiki spelling test', '-keyout', key, '-out', cert,
        '-addext', 'subjectAltName=' + names, '-addext', 'extendedKeyUsage=serverAuth'], { stdio: 'ignore' });
    return { key: readFileSync(key), cert: readFileSync(cert) };
}

if (options.https) {
    const addresses = Object.values(networkInterfaces()).flat().filter((entry) => entry.family === 'IPv4' && !entry.internal).map((entry) => entry.address);
    createHttpsServer(certificate(addresses), answer).listen(Number(options.port), () => {
        for (const address of addresses) console.log(`https://${address}:${options.port}/`);
    });
} else {
    createHttpServer(answer).listen(Number(options.port), '127.0.0.1', () => console.log(`http://localhost:${options.port}/`));
}
