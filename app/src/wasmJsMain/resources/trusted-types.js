// The page's one Trusted Types policy (the server's CSP: `require-trusted-types-for 'script'; trusted-types default`).
// The bundle only sets script URLs (webpack's chunk loader, `new Worker`): those pass when they name this origin.
// There is no createHTML or createScript, so `innerHTML`, `eval` and friends always throw. Loaded before hiki.js.
(function () {
    "use strict";
    if (!window.trustedTypes || !window.trustedTypes.createPolicy) return;
    window.trustedTypes.createPolicy("default", {
        createScriptURL: function (url) {
            var parsed = new URL(url, document.baseURI);
            if (parsed.origin !== window.location.origin) {
                throw new TypeError("Hiki loads scripts from its own origin only: " + url);
            }
            return parsed.href;
        }
    });
})();
