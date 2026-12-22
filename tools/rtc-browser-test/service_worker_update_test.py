"""Headless Chromium test of the service worker's update install (docs/update-flow.md §4.2): a new build copies the files
whose hash didn't change from the running build's cache and downloads only the others, telling the pages its progress
(`hiki-install-progress`: bytes so far and in all, from sw.js's `sizes`). Needs playwright (python) and a Chromium
(CHROMIUM, default /usr/bin/chromium). From hiki/:

    python3 tools/rtc-browser-test/service_worker_update_test.py app/src/wasmJsMain/resources/service-worker.js

Builds A and B of a tiny fake bundle under one server on port 18811: `same.js` is equal in both, `changed.js` differs.
Prints PASS/FAIL per check; exits 1 on a failure.
"""
import asyncio, hashlib, json, os, sys
from aiohttp import web
from playwright.async_api import async_playwright

WORKER = sys.argv[1]
PORT = int(os.environ.get("HIKI_SW_TEST_PORT", "18811"))
state = {"build": "A", "hits": {}, "stale": None}
# changed.js is big enough for several progress messages' worth of chunks.
FILES = {
    "A": {"same.js": "/*same*/ 1", "changed.js": "/*A*/ " + "a" * 300_000},
    "B": {"same.js": "/*same*/ 1", "changed.js": "/*B*/ " + "b" * 400_000},
    "C": {"same.js": "/*same*/ 1", "changed.js": "/*C*/ " + "c" * 100_000},
}

def page_html(build):
    return f"""<!doctype html><html><head><meta charset=utf-8><meta name=marker content="marker-{build}"></head>
<body>build {build}<script>
window.BUILD = '{build}';
window.progress = [];
navigator.serviceWorker.addEventListener('message', (event) => {{
    if (event.data && event.data.type === 'hiki-install-progress') window.progress.push(event.data);
}});
navigator.serviceWorker.startMessages();
navigator.serviceWorker.register('/sw.js', {{ scope: '/' }});
</script></body></html>"""

def sw_js(build):
    files = FILES[build]
    manifest = {
        "version": "v" + build, "development": False, "files": sorted(files), "lazyFiles": [], "pageMarker": "marker-" + build,
        "hashes": {name: hashlib.sha256(text.encode()).hexdigest()[:16] for name, text in files.items()},
        "sizes": {name: len(text.encode()) for name, text in files.items()},
    }
    return f"self.HIKI_BUILD = {json.dumps(manifest)};\nimportScripts('/service-worker.js');\n"

async def handle(request):
    build = state["build"]
    path = request.path
    if path == "/":
        return web.Response(text=page_html(build), content_type="text/html", headers={"Cache-Control": "no-store"})
    if path == "/sw.js":
        return web.Response(text=sw_js(build), content_type="text/javascript", headers={"Cache-Control": "no-store"})
    if path == "/service-worker.js":
        return web.Response(text=open(WORKER).read(), content_type="text/javascript", headers={"Cache-Control": "no-store"})
    name = path.lstrip("/")
    if name in FILES[build]:
        state["hits"][(build, name)] = state["hits"].get((build, name), 0) + 1
        # A directory caught half-rewritten (docs/update-flow.md §4.6): this build's sw.js and page, another's file.
        text = FILES[state["stale"]][name] if state["stale"] and name == "changed.js" else FILES[build][name]
        return web.Response(text=text, content_type="text/javascript", headers={"Cache-Control": "no-store"})
    return web.Response(status=404)

failures = 0

def check(label, actual, expected):
    global failures
    ok = actual == expected
    print(("PASS" if ok else "FAIL"), label, "->", actual, "" if ok else f"(expected {expected})")
    if not ok:
        failures += 1

async def main():
    app = web.Application()
    app.router.add_route("GET", "/{tail:.*}", handle)
    runner = web.AppRunner(app)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", PORT).start()
    base = f"http://localhost:{PORT}/"
    async with async_playwright() as playwright:
        browser = await playwright.chromium.launch(headless=True, executable_path=os.environ.get("CHROMIUM", "/usr/bin/chromium"))
        context = await browser.new_context()
        page = await context.new_page()
        await page.goto(base)
        await page.wait_for_function("navigator.serviceWorker.controller !== null", timeout=15000)
        first = await page.evaluate("window.progress")
        check("first install downloads both files", (state["hits"].get(("A", "same.js")), state["hits"].get(("A", "changed.js"))), (1, 1))
        check("first install's total is both files' size", first[0]["total"] if first else None, sum(len(t) for t in FILES["A"].values()))

        state["build"] = "B"
        await page.evaluate("window.progress = []")
        await page.evaluate("""async () => {
            const registration = await navigator.serviceWorker.getRegistration('/');
            await registration.update();
            await new Promise((resolve) => { const wait = () => registration.waiting ? resolve() : setTimeout(wait, 50); wait(); });
        }""")
        progress = await page.evaluate("window.progress")
        counting = [message for message in progress if not message.get("done")]
        check("update copies the unchanged file (no request)", state["hits"].get(("B", "same.js"), 0), 0)
        check("update downloads the changed file once", state["hits"].get(("B", "changed.js"), 0), 1)
        check("update's total is the changed file only", counting[0]["total"] if counting else None, len(FILES["B"]["changed.js"]))
        check("update's last count reaches the total", counting[-1]["loaded"] if counting else None, len(FILES["B"]["changed.js"]))
        check("update says it is done", any(message.get("done") for message in progress), True)
        copied = await page.evaluate("caches.open('hiki-app-vB').then((cache) => cache.match('/same.js')).then((response) => response && response.text())")
        check("the copied file is in the new build's cache", copied, FILES["B"]["same.js"])
        downloaded = await page.evaluate("caches.open('hiki-app-vB').then((cache) => cache.match('/changed.js')).then((response) => response && response.text())")
        check("the downloaded file is in the new build's cache", downloaded == FILES["B"]["changed.js"], True)
        content_type = await page.evaluate("caches.open('hiki-app-vB').then((cache) => cache.match('/changed.js')).then((response) => response.headers.get('content-type'))")
        check("the cached file keeps its content type", content_type.split(";")[0], "text/javascript")

        # §4.6: build C's sw.js and page, but B's changed.js (the server's directory is being rewritten). The install
        # must not cache it: it downloads it again once, then fails; nothing of C stays.
        state["build"], state["stale"] = "C", "B"
        outcome = await page.evaluate("""async () => {
            const registration = await navigator.serviceWorker.getRegistration('/');
            await registration.update().catch(() => {});
            const worker = registration.installing;
            if (worker) await new Promise((resolve) => { const wait = () => ['installed', 'redundant'].includes(worker.state) ? resolve() : setTimeout(wait, 50); wait(); });
            return { state: worker ? worker.state : 'none', cache: await caches.has('hiki-app-vC') };
        }""")
        check("a file of another build fails the install", outcome["state"], "redundant")
        check("a failed install leaves no cache", outcome["cache"], False)
        check("the mismatching file is downloaded again once", state["hits"].get(("C", "changed.js"), 0), 2)
        state["stale"] = None
        await page.evaluate("""async () => {
            const registration = await navigator.serviceWorker.getRegistration('/');
            await registration.update();
            const worker = registration.installing;
            await new Promise((resolve) => { const wait = () => worker.state === 'installed' ? resolve() : setTimeout(wait, 50); wait(); });
        }""")
        cached = await page.evaluate("caches.open('hiki-app-vC').then((cache) => cache.match('/changed.js')).then((response) => response && response.text())")
        check("once the directory is whole, the install takes the right file", cached == FILES["C"]["changed.js"], True)
        await browser.close()
    await runner.cleanup()
    print("FAILURES", failures)
    sys.exit(1 if failures else 0)

asyncio.run(main())
