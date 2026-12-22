// The dev server (wasmJsBrowserDevelopmentRun) is plain http, so opened from another device over the LAN (NetBird) the
// page isn't a secure context and browser-check.js would show "Hiki needs a secure connection". For the dev server only,
// browser-check.js is served with `window.hikiDevServer = true` in front: it then lets the app start anyway, with the
// in-memory database (WebStore's warning). Builds (wasmJsBrowserDistribution) never pass through here.
;(function (config) {
    if (!config.devServer) return;
    const fs = require('fs');
    const path = require('path');
    // This config sits in build/wasm/packages/<package>/: four levels below the root project (hiki/).
    const browserCheckPath = path.resolve(__dirname, '../../../../app/src/wasmJsMain/resources/browser-check.js');
    const previous = config.devServer.setupMiddlewares;
    config.devServer.setupMiddlewares = (middlewares, devServer) => {
        middlewares.unshift({
            name: 'hiki-dev-server-flag',
            path: '/browser-check.js',
            middleware: (request, response) => {
                response.setHeader('Content-Type', 'application/javascript; charset=utf-8');
                response.setHeader('Cache-Control', 'no-store');
                response.end('window.hikiDevServer = true;\n' + fs.readFileSync(browserCheckPath, 'utf8'));
            },
        });
        return previous ? previous(middlewares, devServer) : middlewares;
    };
})(config);
