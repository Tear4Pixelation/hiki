// The app must never stay a blank page: if it doesn't start, index.html's "Hiki couldn't start" notice shows why, on
// the device itself (an iPhone has no console without a Mac). Loaded right after browser-check.js, before the app.
//
// Collected from the start: uncaught errors, failed script and stylesheet loads (also an `integrity` mismatch),
// unhandled promise rejections, and CSP / Trusted Types violations. The app marks itself started
// (`data-hiki-started` on <html>, Main.kt) once its first screen shows. The notice appears
// - at once (after a short grace) for what always stops the start: a WebAssembly compile or link error, a script or
//   stylesheet that didn't load, a blocked script (CSP, Trusted Types);
// - otherwise when the app hasn't started after START_TIMEOUT_MILLIS, with whatever was collected.
// Text only (textContent): no HTML, nothing for Trusted Types to refuse.
(function () {
    "use strict";
    var check = window.hikiBrowserCheck;
    if (check && check.reason !== null) return; // browser-check.js already shows why
    var START_TIMEOUT_MILLIS = 60000;
    var FATAL_GRACE_MILLIS = 1500;
    var loadedAt = Date.now();
    var problems = [];
    var shown = false;

    function started() {
        return document.documentElement.hasAttribute("data-hiki-started");
    }

    function seconds() {
        return ((Date.now() - loadedAt) / 1000).toFixed(1) + " s";
    }

    function record(text, fatal) {
        if (started()) return;
        if (problems.length < 20) problems.push("[" + seconds() + "] " + text);
        if (fatal) setTimeout(function () { showWhenVisible(FATAL_GRACE_MILLIS); }, FATAL_GRACE_MILLIS);
    }

    // A hidden tab gets no frames, so the app can't start there (a tab reloaded in the background onto a new build,
    // service-worker-registration.js): the notice waits until the page is shown and the app had [delayMillis] more.
    function showWhenVisible(delayMillis) {
        if (document.visibilityState !== "hidden") {
            show();
            return;
        }
        document.addEventListener("visibilitychange", function onVisible() {
            if (document.visibilityState === "hidden") return;
            document.removeEventListener("visibilitychange", onVisible);
            setTimeout(show, delayMillis);
        });
    }

    function describe(value) {
        if (!value) return String(value);
        return (value.name ? value.name + ": " : "") + (value.message || "") + (value.stack ? "\n" + value.stack : "") ||
            String(value);
    }

    function isWasmFailure(value) {
        var name = value && value.name;
        return name === "CompileError" || name === "LinkError" || /wasm|webassembly/i.test(String(value && value.message));
    }

    window.addEventListener("error", function (event) {
        var target = event.target;
        if (target && target !== window && (target.tagName === "SCRIPT" || target.tagName === "LINK")) {
            // hiki.js refused: hiki-loader.js may try once more from the server without the offline copy (it reloads
            // the page, or reports here if it can't).
            var retrying = typeof window.hikiRecoverAppScript === "function" && window.hikiRecoverAppScript(target);
            record("Could not load " + (target.src || target.href) + " (network, or its integrity didn't match)" +
                (retrying ? "; trying again from the server" : ""), !retrying);
            return;
        }
        var where = event.filename ? " (" + event.filename + ":" + event.lineno + ")" : "";
        record("Error: " + (event.error ? describe(event.error) : event.message) + where, isWasmFailure(event.error));
    }, true);

    window.addEventListener("unhandledrejection", function (event) {
        record("Unhandled rejection: " + describe(event.reason), isWasmFailure(event.reason));
    });

    document.addEventListener("securitypolicyviolation", function (event) {
        var blocksScript = /^(script-src|require-trusted-types-for|trusted-types|worker-src)/.test(event.effectiveDirective || "");
        record("Blocked by the page's security policy: " + event.effectiveDirective + " (" + (event.blockedURI || "inline") + ")" +
            (event.sample ? " sample: " + event.sample : ""), blocksScript);
    });

    function downloads() {
        if (!window.performance || !performance.getEntriesByType) return "";
        return performance.getEntriesByType("resource").map(function (entry) {
            var name = entry.name.split("/").pop() || entry.name;
            return "  " + name + ": " + Math.round((entry.transferSize || entry.encodedBodySize || 0) / 1024) + " KB in " +
                Math.round(entry.duration) + " ms";
        }).join("\n");
    }

    function show() {
        if (shown || started()) return;
        shown = true;
        var lines = [
            problems.length > 0 ? problems.join("\n") : "No error was reported; the app didn't start within " + seconds() + ".",
            "",
            "Browser: " + navigator.userAgent,
            "Screen: " + innerWidth + "x" + innerHeight + " @" + devicePixelRatio + ", secure: " + window.isSecureContext +
                ", Trusted Types: " + !!window.trustedTypes,
            "Page: " + location.pathname + ", " + seconds() + " after load",
            "Downloads:\n" + (downloads() || "  none"),
        ];
        var detail = document.getElementById("hiki-start-failed-detail");
        if (detail) detail.textContent = lines.join("\n");
        document.documentElement.setAttribute("data-hiki-start-failed", "");
        console.error("Hiki couldn't start:\n" + lines.join("\n"));
    }

    // The app's own report of a start that can't finish (Main.kt: fonts that never arrive).
    window.hikiReportStartProblem = function (text) {
        record(String(text), true);
    };

    // The start counts from when hiki-loader.js loads the app: a first visit's download (shown with its progress) or an
    // update at the start comes before (docs/update-flow.md §4.3). Without the loader's signal: from here, as before.
    var armed = false;
    function arm() {
        if (armed) return;
        armed = true;
        setTimeout(function () { showWhenVisible(START_TIMEOUT_MILLIS); }, START_TIMEOUT_MILLIS);
    }
    if (window.hikiAppScriptInjected) arm();
    else window.addEventListener("hiki-app-script", arm);
    // A loader that never starts the app (it always does, after at most its stall timeouts) still gets the notice.
    setTimeout(arm, 10 * 60 * 1000);
})();
