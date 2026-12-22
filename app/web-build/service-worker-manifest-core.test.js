// node --test hiki/app/web-build/   (docs/update-flow.md §4.2: the sw.js manifest)
'use strict';
const test = require('node:test');
const assert = require('node:assert');
const { buildManifest, serviceWorkerSource, fileHash } = require('./service-worker-manifest-core.js');

function build(files) {
    return new Map(Object.entries(files).map(([name, text]) => [name, Buffer.from(text)]));
}

const baseFiles = {
    'hiki.js': 'app code',
    'app.wasm': 'wasm bytes',
    'fonts/inter.ttf': 'font',
    'fonts/noto-color-emoji.woff2': 'emoji',
    'index.html': '<html>',
    'hiki.js.map': 'map',
    '322.js.LICENSE.txt': 'licence',
    'service-worker.js': 'worker',
};

test('served files are listed, lazy ones apart, maps and the page left out', () => {
    const manifest = buildManifest(build(baseFiles), false);
    assert.deepStrictEqual(manifest.files, ['app.wasm', 'fonts/inter.ttf', 'hiki.js']);
    assert.deepStrictEqual(manifest.lazyFiles, ['fonts/noto-color-emoji.woff2']);
    assert.deepStrictEqual(Object.keys(manifest.hashes).sort(), ['app.wasm', 'fonts/inter.ttf', 'fonts/noto-color-emoji.woff2', 'hiki.js']);
});

test('sizes are the bytes before compression, hashes 16 hex of sha-256', () => {
    const manifest = buildManifest(build(baseFiles), false);
    assert.strictEqual(manifest.sizes['app.wasm'], Buffer.byteLength('wasm bytes'));
    assert.match(manifest.hashes['hiki.js'], /^[0-9a-f]{16}$/);
    assert.strictEqual(manifest.hashes['hiki.js'], fileHash(Buffer.from('app code')));
});

test('a changed file changes only its own hash, and the version', () => {
    const before = buildManifest(build(baseFiles), false);
    const after = buildManifest(build({ ...baseFiles, 'app.wasm': 'new wasm bytes' }), false);
    assert.notStrictEqual(after.version, before.version);
    assert.notStrictEqual(after.hashes['app.wasm'], before.hashes['app.wasm']);
    assert.strictEqual(after.hashes['hiki.js'], before.hashes['hiki.js']);
    assert.strictEqual(after.hashes['fonts/inter.ttf'], before.hashes['fonts/inter.ttf']);
});

test('index.html counts for the version though it is not listed; maps do not', () => {
    const base = buildManifest(build(baseFiles), false);
    assert.notStrictEqual(buildManifest(build({ ...baseFiles, 'index.html': '<html lang=en>' }), false).version, base.version);
    assert.strictEqual(buildManifest(build({ ...baseFiles, 'hiki.js.map': 'other map' }), false).version, base.version);
});

test('production has the SRI marker of hiki.js, development none', () => {
    assert.match(buildManifest(build(baseFiles), false).pageMarker, /^sha384-/);
    assert.strictEqual(buildManifest(build(baseFiles), true).pageMarker, null);
});

test('sw.js starts with the version, as the server reads it', () => {
    const manifest = buildManifest(build(baseFiles), false);
    const source = serviceWorkerSource(manifest);
    const match = /self\.HIKI_BUILD = \{"version":"([0-9a-f]{8,64})"/.exec(source.slice(0, 4096));
    assert.ok(match);
    assert.strictEqual(match[1], manifest.version);
    assert.ok(source.endsWith("importScripts('/service-worker.js');\n"));
});
