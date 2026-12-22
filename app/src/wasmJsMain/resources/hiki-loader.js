// Starts the web app and keeps it up to date (docs/update-flow.md §4.2, §4.3; docs/deploy.md "Offline web app"). A file,
// not inline: the server's CSP allows no inline script. Loaded after trusted-types.js, whose default policy passes the
// same-origin script URLs set here (the service worker's, hiki.js's).
//
// The loading screen (index.html's #hiki-loading, hiki.css) shows from the first paint; this script says what it shows
// (`data-hiki-loading` on <html>: "start", "download", "update", "switch") until the app marks itself started.
//
// At a start, before any of the app's files load:
// - First visit (no service worker controls the page yet): the worker installs, downloading every file once and telling
//   its progress ("Downloading Hiki", determinate); the app starts once the worker controls the page, so its files come
//   from the cache, never twice from the network.
// - A new build is waiting (downloaded earlier): it takes over and the page reloads at once ("Updating Hiki…"), before
//   the old build even loads. A new build is being downloaded: its progress ("Updating Hiki"), then the same.
// - Otherwise: hiki.js (from index.html's <template>, with its SRI hash).
// While the app runs:
// - A new build found later (the hourly check, the tab shown again, the server's webBuild changing in the sync socket's
//   hello: `window.hikiCheckForUpdate`) downloads in the background; once it waits, the app shows "A new version of Hiki
//   is ready · Reload" (`window.hikiOnUpdate`, `window.hikiReloadNow`). Ignored, the tab switches the next time it is
//   hidden, after the app flushed (`window.hikiPrepareReload`, Main.kt), never while it is looked at.
// - Another tab switched to a new build (this tab lost its worker): this tab reloads when it is next hidden, likewise.
// - The server says this app is too old (`window.hikiUpdateNow`, called by the app once sync stopped with "Update Hiki"
//   and everything is flushed): the new build is fetched with its progress, activated, and the page reloads once.
(function () {
    "use strict";
    var root = document.documentElement;
    // docs/web-load-perf.md: the start's moments as `performance.mark("hiki:…")` (the app adds its own).
    function mark(name) {
        try {
            performance.mark("hiki:" + name);
        } catch (unavailable) {
            // Measuring only.
        }
    }
    mark("loader");
    // The page came only after the service worker gave up waiting for the server (PAGE_NETWORK_WAIT_MILLIS in
    // service-worker.js): a network that reaches nothing. The start then waits for nothing else from the server (the
    // update check here; the app's health check and session check, `window.hikiServerUnanswered`), docs/web-load-perf.md.
    var serverUnanswered = false;
    try {
        var navigation = performance.getEntriesByType("navigation")[0];
        serverUnanswered = !!navigation && navigation.workerStart > 0 && navigation.responseStart - navigation.requestStart >= 2500;
    } catch (unavailable) {
        // No navigation timing: no shortcut.
    }
    window.hikiServerUnanswered = serverUnanswered;
    var FORCED_UPDATE_KEY = "hiki.update.forcedAt";
    // A server without a newer build than this tab's (its install failed, say) must not reload the tab in a loop.
    var FORCED_UPDATE_INTERVAL_MILLIS = 10 * 60 * 1000;
    // A start asks the server for a new sw.js (4 KB) before it decides; offline or slow, it starts what it has.
    // (Same sw.js: answered in milliseconds. A new one: answered once the new worker runs, ~2 s on a busy machine.)
    // docs/web-load-perf.md: at most 3 s (a network that reaches nothing held every start this long), and not at all
    // when the browser knows it is offline; a build found later still comes as the toast.
    var START_UPDATE_CHECK_MILLIS = 3000;
    // After the check answered "same sw.js": how long a start still waits for `updatefound` (it comes a task later).
    var START_UPDATE_GRACE_MILLIS = 150;
    // A start waiting for a download gives up (starts the build it has; the toast comes later) after this long
    // without progress.
    var START_DOWNLOAD_STALL_MILLIS = 15000;
    // A switch that doesn't happen (the worker never takes over) starts the app anyway.
    var SWITCH_TIMEOUT_MILLIS = 8000;
    var UPDATE_CHECK_INTERVAL_MILLIS = 60 * 60 * 1000;
    var VISIBLE_CHECK_MIN_INTERVAL_MILLIS = 5 * 60 * 1000;
    // The wavy bar (M3 Expressive determinate linear progress): 4 dp stroke, 4 dp gap, amplitude 3 dp, wavelength 40 dp.
    var BAR_WIDTH = 240, BAR_MIDDLE = 5, BAR_STROKE = 4, BAR_GAP = 4, WAVE_AMPLITUDE = 3, WAVE_LENGTH = 40;

    var serviceWorkerUsed = ("serviceWorker" in navigator) && window.isSecureContext && window.location.pathname === "/";
    var appStarted = false;
    var registration = null;
    var hadController = serviceWorkerUsed && !!navigator.serviceWorker.controller;
    // This tab asked a new build to take over: reload as soon as it controls the page.
    var reloadOnControllerChange = false;
    // Another tab switched to a new build: reload when hidden.
    var reloadWhenHidden = false;
    var forcedUpdate = false;
    var lastCheckAt = Date.now();
    // What the app shows: "idle", "downloading" (bytes), "ready" (waiting: the toast), "failed" (a forced update).
    var update = { phase: "idle", loaded: 0, total: 0 };
    var listeners = [];
    // The hiki.js element startApp added, and whether its recovery (window.hikiRecoverAppScript) is under way.
    var appScript = null;
    var recovering = false;
    var RECOVERY_KEY = "hiki.appScript.recoveredAt";
    // At most one recovery per tab in this long: a server that keeps serving mismatched files gets the error page.
    var RECOVERY_INTERVAL_MILLIS = 2 * 60 * 1000;
    var RECOVERY_SERVER_CHECK_MILLIS = 5000;

    // region Loading screen

    function byId(id) {
        return document.getElementById(id);
    }

    function setText(id, text) {
        var element = byId(id);
        if (element) element.textContent = text;
    }

    function megabytes(bytes) {
        return (bytes / 1000000).toFixed(1);
    }

    /** "start" (icon, then the loading indicator), "download" / "update" (bar and bytes), "switch" ("Updating Hiki…"). */
    function showLoading(mode) {
        if (appStarted && mode !== "switch") return;
        root.setAttribute("data-hiki-loading", mode);
        loadingMode = mode;
        applyLoadingTexts();
    }

    // This script runs in <head>: the screen's texts exist only once the body is parsed.
    var loadingMode = null;
    document.addEventListener("DOMContentLoaded", function () { applyLoadingTexts(); });

    function applyLoadingTexts() {
        var mode = loadingMode;
        if (mode === "download") {
            setText("hiki-loading-title", "Downloading Hiki");
            setText("hiki-loading-note", "Next time Hiki starts at once, also offline.");
        } else if (mode === "update") {
            setText("hiki-loading-title", "Updating Hiki");
            setText("hiki-loading-note", "");
        } else if (mode === "switch") {
            setText("hiki-loading-title", "Updating Hiki…");
            setText("hiki-loading-detail", "");
            setText("hiki-loading-note", "");
        }
    }

    /** The wavy bar at [loaded] of [total] bytes, and "4.2 of 10.6 MB". The wave stands still: it only grows. */
    function drawProgress(loaded, total) {
        var fraction = total > 0 ? Math.max(0, Math.min(1, loaded / total)) : 0;
        var end = Math.max(BAR_STROKE / 2, fraction * BAR_WIDTH);
        // The wave flattens at the very start and towards 100 %, as Material's does.
        var amplitude = WAVE_AMPLITUDE * Math.min(1, fraction * 8) * Math.min(1, (1 - fraction) * 12);
        var path = "";
        for (var x = BAR_STROKE / 2; x <= end; x += 2) {
            var y = BAR_MIDDLE + amplitude * Math.sin((x / WAVE_LENGTH) * Math.PI * 2);
            path += (path ? "L" : "M") + x.toFixed(1) + " " + y.toFixed(2);
        }
        var active = byId("hiki-loading-active");
        if (active) active.setAttribute("d", path);
        var track = byId("hiki-loading-track");
        if (track) {
            var trackStart = Math.min(BAR_WIDTH, end + BAR_GAP + BAR_STROKE);
            track.setAttribute("x1", String(trackStart));
            track.setAttribute("visibility", trackStart < BAR_WIDTH - BAR_STROKE / 2 ? "visible" : "hidden");
        }
        var stop = byId("hiki-loading-stop");
        if (stop) stop.setAttribute("visibility", fraction < 1 ? "visible" : "hidden");
        setText("hiki-loading-detail", total > 0 ? megabytes(Math.min(loaded, total)) + " of " + megabytes(total) + " MB" : "");
    }

    // endregion

    // region The app

    /** Loads hiki.js (index.html's <template> holds its tag, with the SRI hash the production build wrote). */
    function startApp() {
        if (appStarted) return;
        appStarted = true;
        mark("app-script");
        root.setAttribute("data-hiki-loading", "start");
        var template = byId("hiki-app-script");
        var original = template && template.content ? template.content.querySelector("script") : null;
        var script = document.createElement("script");
        var integrity = original ? original.getAttribute("integrity") : null;
        if (integrity) script.integrity = integrity;
        script.src = original ? original.getAttribute("src") : "hiki.js";
        script.addEventListener("load", function () { mark("app-script-loaded"); });
        appScript = script;
        document.head.appendChild(script);
        // startup-diagnostics.js counts the start from here (a first download may take a while before).
        window.hikiAppScriptInjected = true;
        window.dispatchEvent(new Event("hiki-app-script"));
    }

    function setUpdate(phase, loaded, total) {
        update = { phase: phase, loaded: loaded || 0, total: total || 0 };
        for (var i = 0; i < listeners.length; i++) {
            try {
                listeners[i](update.phase, update.loaded, update.total);
            } catch (failure) {
                console.warn("Hiki: an update listener failed", failure);
            }
        }
    }

    /** The app's view of updates: [listener] gets (phase, loaded bytes, total bytes) now and on every change. */
    window.hikiOnUpdate = function (listener) {
        listeners.push(listener);
        listener(update.phase, update.loaded, update.total);
    };

    /** Asks the app whether reloading now loses nothing (flushed); without the app yet: yes. */
    function whenSafe(then) {
        var prepare = window.hikiPrepareReload;
        if (typeof prepare !== "function") {
            then();
            return;
        }
        prepare(function (safe) {
            if (safe) then();
        });
    }

    // endregion

    // region Recovery: hiki.js refused

    /**
     * hiki.js didn't load (its integrity didn't match the page's, or no answer) while the offline copy is in use: the
     * page and hiki.js came from different builds (a cache filled by an older worker from a server being updated,
     * docs/update-flow.md §4.6). Once per RECOVERY_INTERVAL_MILLIS, and only if the server answers (offline, the cached
     * copy is all there is): every service worker of this origin is unregistered and its build caches deleted, then the
     * page reloads, so the page and hiki.js both come from the server and the worker installs afresh. startup-
     * diagnostics.js asks this before it shows "Hiki couldn't start"; false = no retry (show it).
     */
    window.hikiRecoverAppScript = function (element) {
        if (!serviceWorkerUsed || !appScript || element !== appScript || recovering) return false;
        try {
            var last = Number(window.sessionStorage.getItem(RECOVERY_KEY));
            if (last && Date.now() - last < RECOVERY_INTERVAL_MILLIS) return false;
            window.sessionStorage.setItem(RECOVERY_KEY, String(Date.now()));
        } catch (unavailable) {
            // No sessionStorage, no loop guard: no recovery.
            return false;
        }
        recovering = true;
        console.warn("Hiki: hiki.js was refused; trying again from the server without the offline copy.");
        serverAnswers().then(function (answers) {
            if (!answers) throw new Error("the server doesn't answer");
            return navigator.serviceWorker.getRegistrations();
        }).then(function (registrations) {
            return Promise.all(registrations.map(function (registration) { return registration.unregister(); }));
        }).then(function () {
            return caches.keys();
        }).then(function (names) {
            return Promise.all(names.filter(function (name) {
                return name.indexOf("hiki-app-") === 0 || name === "hiki-meta";
            }).map(function (name) { return caches.delete(name); }));
        }).then(function () {
            window.location.reload();
        }, function (failure) {
            recovering = false;
            if (typeof window.hikiReportStartProblem === "function") {
                window.hikiReportStartProblem("Could not load hiki.js, and retrying without the offline copy failed: " + failure);
            }
        });
        return true;
    };

    /** True if the server answers (the API is never served by the service worker); false offline or after a while. */
    function serverAnswers() {
        return new Promise(function (resolve) {
            setTimeout(function () { resolve(false); }, RECOVERY_SERVER_CHECK_MILLIS);
            fetch("/api/v1/health", { cache: "no-store", credentials: "same-origin" }).then(function (response) {
                resolve(response.ok);
            }, function () { resolve(false); });
        });
    }

    // endregion

    window.hikiUpdateNow = function () {
        return false;
    };
    window.hikiReloadNow = function () {
        whenSafe(function () { window.location.reload(); });
    };
    window.hikiCheckForUpdate = function () {};

    if (!serviceWorkerUsed) {
        // No offline copy (a link view, http, a development server): the page's files come from the server as they are.
        window.hikiUpdateNow = function () {
            window.location.reload();
            return true;
        };
        startApp();
        return;
    }

    // region Service worker

    navigator.serviceWorker.addEventListener("message", function (event) {
        var data = event.data || {};
        if (data.type === "hiki-install-progress") {
            if (data.done) return;
            noteProgress();
            if (!appStarted) drawProgress(data.loaded, data.total);
            else if (update.phase === "downloading" || forcedUpdate) setUpdate("downloading", data.loaded, data.total);
        } else if (data.type === "hiki-install-failed") {
            if (forcedUpdate) setUpdate("failed");
            else if (update.phase === "downloading") setUpdate("idle");
        }
    });
    // Messages to a page no worker controls yet (a first visit) wait for this, or for the document to finish loading.
    navigator.serviceWorker.startMessages();

    navigator.serviceWorker.addEventListener("controllerchange", function () {
        if (!hadController) {
            // A first visit: the new worker took over, so the app's files now come from its cache.
            hadController = true;
            if (!reloadOnControllerChange) {
                startApp();
                return;
            }
        }
        if (reloadOnControllerChange) {
            window.location.reload();
        } else {
            reloadWhenHidden = true;
        }
    });

    document.addEventListener("visibilitychange", function () {
        if (document.visibilityState === "visible") {
            if (Date.now() - lastCheckAt > VISIBLE_CHECK_MIN_INTERVAL_MILLIS) checkForUpdate();
            return;
        }
        if (!appStarted) return;
        // Not safe (something couldn't be written yet) or visible again: the next time it is hidden.
        if (reloadWhenHidden) {
            whenSafe(function () {
                if (reloadWhenHidden && document.visibilityState === "hidden") window.location.reload();
            });
        } else if (update.phase === "ready") {
            whenSafe(function () {
                if (document.visibilityState === "hidden") switchToWaiting();
            });
        }
    });

    var stallTimer = 0;
    var stallMillis = 0;
    var onStall = null;

    function noteProgress() {
        if (!onStall) return;
        clearTimeout(stallTimer);
        stallTimer = setTimeout(onStall, stallMillis);
    }

    function watchStall(millis, then) {
        stallMillis = millis;
        onStall = function () {
            onStall = null;
            then();
        };
        noteProgress();
    }

    function stopWatchingStall() {
        onStall = null;
        clearTimeout(stallTimer);
    }

    function forcedUpdateTooSoon() {
        try {
            var last = Number(window.sessionStorage.getItem(FORCED_UPDATE_KEY));
            if (last && Date.now() - last < FORCED_UPDATE_INTERVAL_MILLIS) return true;
            window.sessionStorage.setItem(FORCED_UPDATE_KEY, String(Date.now()));
        } catch (unavailable) {
            // No sessionStorage: no loop guard, but the app asks only once per session anyway.
        }
        return false;
    }

    function checkForUpdate() {
        lastCheckAt = Date.now();
        if (!registration) return Promise.resolve();
        return registration.update().catch(function () {});
    }

    /** The waiting build takes over; the page reloads once it controls it ("Updating Hiki…" meanwhile). */
    function switchToWaiting() {
        if (!registration || !registration.waiting) return false;
        reloadOnControllerChange = true;
        if (!appStarted) showLoading("switch");
        registration.waiting.postMessage("skipWaiting");
        setTimeout(function () {
            if (!appStarted) startApp();
        }, SWITCH_TIMEOUT_MILLIS);
        return true;
    }

    /** Follows an installing worker of a running app: "downloading", then "ready" (the toast) or back to "idle". */
    function followInstall(worker) {
        if (!worker || !hadController) return;
        setUpdate("downloading", 0, 0);
        worker.addEventListener("statechange", function () {
            if (worker.state === "installed") {
                if (forcedUpdate) {
                    worker.postMessage("skipWaiting");
                } else {
                    setUpdate("ready");
                }
            } else if (worker.state === "redundant" && update.phase === "downloading") {
                if (forcedUpdate) {
                    setUpdate("failed");
                    console.warn("Hiki: the new version could not be installed.");
                } else {
                    setUpdate("idle");
                }
            }
        });
    }

    /** At a start: a download is under way. Show it; switch when it is done; start the old build if it stalls. */
    function waitForInstallAtStart(worker) {
        showLoading("update");
        drawProgress(0, 0);
        watchStall(START_DOWNLOAD_STALL_MILLIS, function () {
            startApp();
            followInstall(worker);
        });
        worker.addEventListener("statechange", function () {
            if (appStarted) return;
            if (worker.state === "installed") {
                stopWatchingStall();
                if (!switchToWaiting()) startApp();
            } else if (worker.state === "redundant") {
                stopWatchingStall();
                startApp();
            }
        });
    }

    function watchWhileRunning() {
        registration.addEventListener("updatefound", function () {
            followInstall(registration.installing);
        });
        if (registration.waiting && hadController) setUpdate("ready");
        setInterval(checkForUpdate, UPDATE_CHECK_INTERVAL_MILLIS);
    }

    window.hikiCheckForUpdate = function () {
        checkForUpdate();
    };

    window.hikiReloadNow = function () {
        whenSafe(function () {
            if (!switchToWaiting()) window.location.reload();
        });
    };

    window.hikiUpdateNow = function () {
        if (forcedUpdateTooSoon()) return false;
        forcedUpdate = true;
        reloadOnControllerChange = true;
        if (!registration) {
            window.location.reload();
            return true;
        }
        setUpdate("downloading", 0, 0);
        checkForUpdate().then(function () {
            if (registration.waiting) {
                registration.waiting.postMessage("skipWaiting");
            } else if (registration.installing) {
                // followInstall (updatefound) tells it to take over once installed.
                if (update.phase !== "downloading") setUpdate("downloading", 0, 0);
            } else {
                // Nothing newer than the active worker: another tab already switched to the new build, which a reload loads.
                window.location.reload();
            }
        });
        return true;
    };

    if (!hadController) {
        // First visit (or a hard reload, which bypasses the worker): the worker's install brings every file once.
        showLoading("download");
        drawProgress(0, 0);
        watchStall(START_DOWNLOAD_STALL_MILLIS, startApp);
    }

    navigator.serviceWorker.register("/sw.js", { scope: "/" }).then(function (registered) {
        registration = registered;
        if (!hadController) {
            if (registered.active && !registered.installing && !registered.waiting) {
                // Installed before (a hard reload): nothing to wait for.
                stopWatchingStall();
                startApp();
            } else {
                var installing = registered.installing || registered.waiting;
                if (installing) {
                    installing.addEventListener("statechange", function () {
                        if (installing.state === "redundant") {
                            stopWatchingStall();
                            startApp();
                        }
                    });
                }
            }
            watchWhileRunning();
            return;
        }
        if (registered.waiting) {
            switchToWaiting();
            watchWhileRunning();
            return;
        }
        var answered = false;
        var decide = function () {
            if (answered) return;
            answered = true;
            registered.removeEventListener("updatefound", decide);
            if (registered.waiting) {
                switchToWaiting();
            } else if (registered.installing) {
                waitForInstallAtStart(registered.installing);
            } else {
                startApp();
            }
            watchWhileRunning();
        };
        // A new sw.js shows as `updatefound` (and `installing`) a task after `update()` resolved (Chromium): decide on
        // whichever comes first, giving the new worker a moment to appear.
        registered.addEventListener("updatefound", decide);
        if (navigator.onLine === false || serverUnanswered) {
            decide();
            return;
        }
        checkForUpdate().then(function () { setTimeout(decide, START_UPDATE_GRACE_MILLIS); });
        setTimeout(decide, START_UPDATE_CHECK_MILLIS);
    }).catch(function (error) {
        console.warn("Hiki: the service worker could not be registered; the app won't start offline.", error);
        stopWatchingStall();
        startApp();
    });

    // endregion
})();
