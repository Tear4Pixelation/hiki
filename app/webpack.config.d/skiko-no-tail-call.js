// Keeps Skiko's Wasm calls out of JS tail position: Safari 27.2 shows a white page otherwise (WebKit bug 329421; see
// app/webpack/skiko-no-tail-call.cjs). The check fails the build when a wrapper still tail-calls Wasm after
// minification (or a Skiko update ships them in another form the loader doesn't rewrite).
;(function (config) {
    // This config sits in build/wasm/packages/<package>/: four levels below the root project (hiki/).
    const skikoLoaderPath = require('path').resolve(__dirname, '../../../../app/webpack/skiko-no-tail-call.cjs');
    const { findTailCallWrappers } = require(skikoLoaderPath);

    config.module.rules.push({ test: /[\\/]skiko\.mjs$/, loader: skikoLoaderPath });

    config.plugins.push({
        apply(compiler) {
            const { Compilation, WebpackError } = compiler.webpack;
            compiler.hooks.thisCompilation.tap('SkikoNoTailCallCheck', (compilation) => {
                compilation.hooks.processAssets.tap(
                    { name: 'SkikoNoTailCallCheck', stage: Compilation.PROCESS_ASSETS_STAGE_ANALYSE },
                    (assets) => {
                        for (const [name, asset] of Object.entries(assets)) {
                            if (!/\.m?js$/.test(name)) continue;
                            const left = findTailCallWrappers(asset.source().toString());
                            if (left.length > 0) {
                                const message = `${name}: ${left.length} skiko wrapper(s) still tail-call Wasm (Safari 27.2 white page)`;
                                compilation.errors.push(new WebpackError(`${message}, e.g. ${left[0]}`));
                            }
                        }
                    },
                );
            });
        },
    });
})(config);
