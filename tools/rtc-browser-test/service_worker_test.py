"""Headless Chromium test of the web app's service worker (docs/deploy.md "Offline web app"): a tab that waits to
reload onto a new build keeps getting its own build's files; lazy files are cached on first use; old caches go once
their tabs are gone. Needs playwright (python) and a Chromium (CHROMIUM, default /usr/bin/chromium). From hiki/:

    python3 tools/rtc-browser-test/service_worker_test.py app/src/wasmJsMain/resources/service-worker.js [<previous worker>]

Builds A, B and C of a tiny fake bundle are swapped under one server on port 18810; build A runs <previous worker> (the
service-worker.js of the last release, to test the switch from it; default: the same file), B and C the one under
test. Prints PASS/FAIL per check; exits 1 on a failure.
"""
import asyncio, json, os, sys
from aiohttp import web
from playwright.async_api import async_playwright

NEW_SW = sys.argv[1]
OLD_SW = sys.argv[2] if len(sys.argv) > 2 else NEW_SW
PORT = 18810
state = {"build": "A"}

def page_html(build):
    return f"""<!doctype html><html><head><meta charset=utf-8><meta name=marker content="marker-{build}"></head>
<body>build {build}<script>
window.BUILD = '{build}';
navigator.serviceWorker.register('/sw.js', {{ scope: '/' }});
</script></body></html>"""

def sw_js(build):
    manifest = {"version": "v" + build, "development": False, "files": ["late.js", "chunk.js"],
                "lazyFiles": ["fonts/noto-color-emoji.woff2"], "pageMarker": "marker-" + build}
    return f"self.HIKI_BUILD = {json.dumps(manifest)};\nimportScripts('/service-worker.js');\n"

async def handle(request):
    build = state["build"]
    path = request.path
    if path == "/":
        return web.Response(text=page_html(build), content_type="text/html", headers={"Cache-Control": "no-store"})
    if path == "/sw.js":
        return web.Response(text=sw_js(build), content_type="text/javascript", headers={"Cache-Control": "no-store"})
    if path == "/service-worker.js":
        source = open(OLD_SW if build == "A" else NEW_SW).read()
        return web.Response(text=source, content_type="text/javascript", headers={"Cache-Control": "no-store"})
    if path in ("/late.js", "/chunk.js"):
        state.setdefault("hits", []).append(path)
        return web.Response(text=f"/*{build}*/ '{path}-{build}'", content_type="text/javascript", headers={"Cache-Control": "no-store"})
    if path == "/fonts/noto-color-emoji.woff2":
        state.setdefault("font_hits", 0)
        state["font_hits"] += 1
        return web.Response(body=b"font-" + build.encode(), content_type="font/woff2", headers={"Cache-Control": "no-store"})
    return web.Response(status=404)

async def text_of(page, path):
    return await page.evaluate("(path) => fetch(path).then((r) => r.text())", path)

async def caches_of(page):
    return sorted(await page.evaluate("caches.keys()"))

async def activate_new_build(page):
    """As another tab's start does: update, then skipWaiting the waiting worker; wait until it controls [page]."""
    await page.evaluate("""async () => {
        const registration = await navigator.serviceWorker.getRegistration('/');
        await registration.update();
        const worker = await new Promise((resolve) => {
            const check = () => {
                if (registration.waiting) return resolve(registration.waiting);
                setTimeout(check, 50);
            };
            check();
        });
        const changed = new Promise((resolve) => navigator.serviceWorker.addEventListener('controllerchange', resolve, { once: true }));
        worker.postMessage('skipWaiting');
        await changed;
    }""")

async def controlled(page):
    await page.wait_for_function("navigator.serviceWorker.controller !== null && navigator.serviceWorker.controller.state === 'activated'", timeout=15000)

def check(label, actual, expected):
    ok = actual == expected
    print(("PASS" if ok else "FAIL"), label, "->", actual, "" if ok else f"(expected {expected})")
    state.setdefault("failures", 0)
    if not ok:
        state["failures"] += 1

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
        tab1 = await context.new_page()
        await tab1.goto(base)
        await tab1.wait_for_function("navigator.serviceWorker.ready.then(() => true)")
        await tab1.reload()
        await controlled(tab1)
        check("tab1 runs A", await tab1.evaluate("window.BUILD"), "A")
        check("tab1 late.js (A, old worker)", await text_of(tab1, "/late.js"), "/*A*/ '/late.js-A'")

        # Deploy B (new worker): another tab switches; tab1 waits to reload, still running A.
        state["build"] = "B"
        await activate_new_build(tab1)
        check("tab1 (still A) gets A's late.js from the kept cache", await text_of(tab1, "/late.js"), "/*A*/ '/late.js-A'")
        check("caches after B activates", await caches_of(tab1), ["hiki-app-vA", "hiki-app-vB", "hiki-meta"])

        tab2 = await context.new_page()
        await tab2.goto(base)
        await controlled(tab2)
        check("tab2 runs B", await tab2.evaluate("window.BUILD"), "B")
        check("tab2 late.js", await text_of(tab2, "/late.js"), "/*B*/ '/late.js-B'")
        state["font_hits"] = 0
        check("tab2 emoji font (lazy, network)", await text_of(tab2, "/fonts/noto-color-emoji.woff2"), "font-B")
        check("tab2 emoji font again (cached)", await text_of(tab2, "/fonts/noto-color-emoji.woff2"), "font-B")
        check("emoji font fetched from the server once", state["font_hits"], 1)
        check("emoji font not precached in A's or B's install", await tab2.evaluate(
            "caches.open('hiki-app-vB').then((c) => c.keys()).then((ks) => ks.filter((k) => k.url.includes('emoji')).length)"), 1)

        # Deploy C: tab2 is switched too; tab1 stays on A, tab2 on B.
        state["build"] = "C"
        await activate_new_build(tab2)
        check("caches after C activates", await caches_of(tab2), ["hiki-app-vA", "hiki-app-vB", "hiki-app-vC", "hiki-meta"])
        check("tab1 (A) chunk.js", await text_of(tab1, "/chunk.js"), "/*A*/ '/chunk.js-A'")
        check("tab2 (B) chunk.js", await text_of(tab2, "/chunk.js"), "/*B*/ '/chunk.js-B'")

        # tab1 reloads (hidden in real life): onto C; A's cache goes at the next check.
        await tab1.reload()
        await controlled(tab1)
        check("tab1 after reload runs C", await tab1.evaluate("window.BUILD"), "C")
        await asyncio.sleep(11)
        check("tab1 (C) chunk.js", await text_of(tab1, "/chunk.js"), "/*C*/ '/chunk.js-C'")
        await asyncio.sleep(1)
        check("A's cache deleted once its tab left", await caches_of(tab1), ["hiki-app-vB", "hiki-app-vC", "hiki-meta"])
        await tab2.close()
        await asyncio.sleep(11)
        await text_of(tab1, "/late.js")
        await asyncio.sleep(1)
        check("B's cache deleted once its tab closed", await caches_of(tab1), ["hiki-app-vC", "hiki-meta"])
        await browser.close()
    await runner.cleanup()
    print("FAILURES", state["failures"])
    sys.exit(1 if state["failures"] else 0)

asyncio.run(main())
