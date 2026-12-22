// Runs before the app (no inline script: the server's CSP allows none). Hiki needs a secure context (https, or this
// computer at localhost) for its storage (OPFS) and its crypto (crypto.subtle), and a browser with WebAssembly and its
// garbage collection (WasmGC: Kotlin/Wasm's objects; Safari 18.2 / iOS 18.2, Chrome 119, Firefox 120), Web Workers,
// WebGL 2 and OPFS. Without them the app can't start; instead of a blank page, index.html's matching notice is shown
// (hiki.css, by the `data-hiki-unsupported` attribute), naming what is missing, and main() doesn't start the app.
// The result is kept in `window.hikiBrowserCheck` for startup-diagnostics.js.
(function () {
    "use strict";
    // The smallest module with a struct type: valid only where WasmGC is supported.
    var wasmGcModule = new Uint8Array([0, 97, 115, 109, 1, 0, 0, 0, 1, 5, 1, 95, 1, 120, 0]);
    function supportsWasmGc() {
        try {
            return WebAssembly.validate(wasmGcModule);
        } catch (error) {
            return false;
        }
    }
    function supportsWebGl2() {
        try {
            return !!document.createElement("canvas").getContext("webgl2");
        } catch (error) {
            return false;
        }
    }
    var missing = [];
    if (typeof WebAssembly !== "object") {
        missing.push("WebAssembly");
    } else if (!supportsWasmGc()) {
        missing.push("WebAssembly garbage collection (WasmGC)");
    }
    if (typeof Worker !== "function") missing.push("Web Workers");
    if (!supportsWebGl2()) missing.push("WebGL 2");
    if (window.isSecureContext) {
        if (!(window.crypto && window.crypto.subtle)) missing.push("Web Crypto");
        if (!(navigator.storage && navigator.storage.getDirectory)) missing.push("the origin private file system (OPFS)");
    }
    // The dev server (webpack.config.d/dev-server-insecure.js) sets hikiDevServer: over plain http from another device
    // the app still starts, with the in-memory database.
    var insecure = !window.isSecureContext && !window.hikiDevServer;
    if (!window.isSecureContext && window.hikiDevServer) {
        console.warn("Hiki dev server: not a secure context; pages are kept in memory only.");
    }
    var reason = insecure ? "insecure" : (missing.length > 0 ? "unsupported" : null);
    window.hikiBrowserCheck = { reason: reason, missing: missing, userAgent: navigator.userAgent };
    if (reason === null) return;
    document.documentElement.setAttribute("data-hiki-unsupported", reason);
    console.error(reason === "insecure"
        ? "Hiki: this page isn't a secure context (open it over https, or at localhost on this computer)."
        : "Hiki: this browser lacks " + missing.join(", ") + ".");
    // The notice names what is missing and the browser (textContent: no HTML, nothing for Trusted Types).
    document.addEventListener("DOMContentLoaded", function () {
        var detail = document.getElementById("hiki-unsupported-detail");
        if (detail && reason === "unsupported") detail.textContent = "Missing: " + missing.join(", ") + ".";
        var browser = document.getElementById("hiki-" + reason + "-browser");
        if (browser) browser.textContent = navigator.userAgent;
    });
})();
