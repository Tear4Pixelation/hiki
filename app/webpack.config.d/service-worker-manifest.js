// Emits sw.js for the offline web app (docs/deploy.md "Offline web app", docs/update-flow.md §4.2): the files this build
// serves with their hashes and sizes, a version (a hash over all of them) and the page marker, then loads the
// hand-written src/wasmJsMain/resources/service-worker.js. The manifest itself is app/web-build/
// service-worker-manifest-core.js (a pure function, tested with `node --test hiki/app/web-build/`).
// The bundle's file names are not content-hashed (hiki.js, 696.js, ...), so the service worker keeps one build's
// files under one versioned cache and never mixes builds.
//
// The list is webpack's output plus the processed resources (hiki.css, the scripts index.html loads, the icons, and
// composeResources/**: fonts Compose loads at runtime). index.html is left out: the app page is `/` (the server
// redirects /index.html there), which the service worker caches itself. `pageMarker` is hiki.js's SRI hash, which
// `wasmJsBrowserDistribution` writes into index.html (same bytes, same digest): the page the service worker caches
// must carry it, so a page from another build is never cached with these files. Development builds have no SRI.
;(function (config) {
    const webpack = require('webpack');
    const fs = require('fs');
    const path = require('path');
    const pluginName = 'HikiServiceWorkerManifest';
    // The dev server (wasmJsBrowserDevelopmentRun) serves from memory and sets no output path: no service worker then.
    if (!config.output || !config.output.path) return;
    const isDevelopment = config.mode === 'development';
    // output.path is app/build/kotlin-webpack/wasmJs/<mode>Executable.
    const appDirectory = path.resolve(config.output.path, '../../../..');
    const resourcesDirectory = path.resolve(appDirectory, 'build/processedResources/wasmJs/main');
    const { buildManifest, serviceWorkerSource } = require(path.resolve(appDirectory, 'web-build/service-worker-manifest-core.js'));

    function listFiles(directory, prefix) {
        if (!fs.existsSync(directory)) return [];
        return fs.readdirSync(directory, { withFileTypes: true }).flatMap((entry) => entry.isDirectory()
            ? listFiles(path.join(directory, entry.name), prefix + entry.name + '/')
            : [prefix + entry.name]);
    }

    config.plugins.push({
        apply(compiler) {
            compiler.hooks.thisCompilation.tap(pluginName, (compilation) => {
                compilation.hooks.processAssets.tap(
                    // After every stage that renames or adds files (minifying, source maps, real content hashes).
                    { name: pluginName, stage: webpack.Compilation.PROCESS_ASSETS_STAGE_REPORT },
                    (assets) => {
                        const contents = new Map();
                        for (const fileName of listFiles(resourcesDirectory, '')) {
                            contents.set(fileName, fs.readFileSync(path.join(resourcesDirectory, fileName)));
                        }
                        for (const fileName of Object.keys(assets)) contents.set(fileName, assets[fileName].buffer());
                        const manifest = buildManifest(contents, isDevelopment);
                        compilation.emitAsset('sw.js', new webpack.sources.RawSource(serviceWorkerSource(manifest)));
                    },
                );
            });
        },
    });
})(config);
