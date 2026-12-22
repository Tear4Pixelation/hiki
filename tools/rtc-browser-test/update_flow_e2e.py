"""End-to-end check of the web update flow (docs/update-flow.md §4.2-§4.4) against a real hosted server, counting
reloads. No passwords in here.

The server runs hosted at http://localhost:$HIKI_SERVER_PORT with HIKI_WEB_DIR = $HIKI_WEB (a copy of the production
bundle that `deploy` changes). A deploy here: hiki.css gains a comment (index.html's SRI hash for it follows) and sw.js
is regenerated with app/web-build/service-worker-manifest-core.js, so the service worker sees a new build whose only
changed file is hiki.css, as after a real rebuild.

Environment: HIKI_TEST_PASSWORDS (JSON {"admin", "anna"}, chmod 600, scratch only), HIKI_TEST_DIR (screenshots, state),
HIKI_WEB, HIKI_SERVER_PORT (default 18752), CHROMIUM (default /usr/bin/chromium).

Commands (from hiki/):
  setup <setup-link>   admin (2FA skipped) and owner Anna; Anna's session saved
  deploy [label]       a new build in HIKI_WEB (hiki.css changed, the current hiki-loader.js, sw.js regenerated)
  first-visit          a fresh browser: loading screen with download progress, files fetched once, app started
  open-tab             Anna's app open; a deploy; `hikiCheckForUpdate` (what the socket's hello triggers): toast, Reload
  new-start            a deploy; then a start: the new build loads without the old one ever starting
  hidden               a deploy while open; the toast ignored; the tab hidden: it switches by itself
  too-old              the sync API answers 426: the dialog opens in Updating and the page restarts once; then Try again
"""
import asyncio, base64, hashlib, json, os, re, subprocess, sys, time

PORT = int(os.environ.get("HIKI_SERVER_PORT", "18752"))
ORIGIN = f"http://localhost:{PORT}"
TEST_DIR = os.environ.get("HIKI_TEST_DIR", os.getcwd())
WEB = os.environ.get("HIKI_WEB", "")
CHROMIUM = os.environ.get("CHROMIUM", "/usr/bin/chromium")
CHROMIUM_ARGS = ["--enable-unsafe-swiftshader", "--use-angle=swiftshader"]
VIEWPORT = {"width": 1200, "height": 800}
HERE = os.path.dirname(os.path.abspath(__file__))
HIKI = os.path.dirname(os.path.dirname(HERE))
STATE = f"{TEST_DIR}/anna_state.json"
# Service worker requests reach the context's events (and routes) only with this (Chromium).
os.environ["PW_EXPERIMENTAL_SERVICE_WORKER_NETWORK_EVENTS"] = "1"


def deploy(label):
    """A new build in WEB: hiki.css changed (and its SRI hash in index.html), sw.js regenerated."""
    css_path = os.path.join(WEB, "hiki.css")
    with open(css_path, "a") as css:
        css.write(f"\n/* deploy {label} {time.time()} */\n")
    # The loader as it is in the repository now (what a rebuild would ship).
    loader = open(os.path.join(HIKI, "app/src/wasmJsMain/resources/hiki-loader.js"), "rb").read()
    open(os.path.join(WEB, "hiki-loader.js"), "wb").write(loader)
    index_path = os.path.join(WEB, "index.html")
    index = open(index_path).read()
    for attribute, name in (("href", "hiki.css"), ("src", "hiki-loader.js")):
        digest = hashlib.sha384(open(os.path.join(WEB, name), "rb").read()).digest()
        integrity = "sha384-" + base64.b64encode(digest).decode()
        index = re.sub(attribute + r'="' + re.escape(name) + r'" integrity="sha384-[^"]+"', f'{attribute}="{name}" integrity="{integrity}"', index)
    open(index_path, "w").write(index)
    script = f"""
const fs = require('fs'), path = require('path');
const core = require({json.dumps(os.path.join(HIKI, 'app/web-build/service-worker-manifest-core.js'))});
const web = {json.dumps(WEB)};
const list = (dir, prefix) => fs.readdirSync(dir, {{ withFileTypes: true }}).flatMap((entry) => entry.isDirectory()
    ? list(path.join(dir, entry.name), prefix + entry.name + '/') : [prefix + entry.name]);
const contents = new Map(list(web, '').filter((name) => name !== 'sw.js').map((name) => [name, fs.readFileSync(path.join(web, name))]));
const manifest = core.buildManifest(contents, false);
fs.writeFileSync(path.join(web, 'sw.js'), core.serviceWorkerSource(manifest));
console.log(manifest.version);
"""
    version = subprocess.run(["node", "-e", script], check=True, capture_output=True, text=True).stdout.strip()
    print("DEPLOY", label, "build", version)
    return version


class Watch:
    """Counts a page's main-frame navigations and the files fetched from the network (page or service worker)."""

    def __init__(self, context, page):
        self.navigations = 0
        self.network = []
        # Document loads only: the app's own history.pushState also fires framenavigated.
        page.on("load", lambda _: self._loaded())
        context.on("requestfinished", self._finished)

    def _loaded(self):
        self.navigations += 1

    async def _finished(self, request):
        try:
            response = await request.response()
        except Exception:
            return
        if response is None or response.from_service_worker:
            return
        path = request.url.replace(ORIGIN, "")
        if path.startswith("/api/") or path.startswith("/sync"):
            return
        self.network.append(path)

    def fetched(self, suffix):
        return [path for path in self.network if path.split("?")[0].endswith(suffix)]


async def started(page, timeout=120000):
    await page.wait_for_function("document.documentElement.hasAttribute('data-hiki-started')", timeout=timeout)


async def follow_update_state(page):
    await page.evaluate("""() => { window.updatePhases = []; window.hikiOnUpdate((phase, loaded, total) => window.updatePhases.push([phase, loaded, total])); }""")


async def wait_phase(page, phase, timeout=60000):
    await page.wait_for_function(f"(window.updatePhases || []).some((entry) => entry[0] === '{phase}')", timeout=timeout)


async def new_context(playwright, signed_in=True):
    browser = await playwright.chromium.launch(executable_path=CHROMIUM, args=CHROMIUM_ARGS)
    # bypass_csp: playwright's wait_for_function evaluates strings, which the page's CSP (no unsafe-eval) refuses.
    context = await browser.new_context(viewport=VIEWPORT, storage_state=STATE if signed_in else None, bypass_csp=True)
    return browser, context


def setup(link):
    from playwright.sync_api import sync_playwright
    secrets = json.load(open(os.environ["HIKI_TEST_PASSWORDS"]))

    def fill_account(page, display_name, username):
        if display_name:
            page.fill("#f_name", display_name)
        page.fill("#f_username", username)
        page.fill("#f_newpw", secrets[username])
        page.fill("#f_repeat", secrets[username])

    def submit(page, selector="#stepform button[type=submit]"):
        page.click(selector)
        page.wait_for_load_state("networkidle")

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(executable_path=CHROMIUM, args=CHROMIUM_ARGS)
        context = browser.new_context(viewport=VIEWPORT)
        page = context.new_page()
        page.goto(link)
        fill_account(page, None, "admin")
        submit(page)
        submit(page, "text=Skip for now")
        fill_account(page, "Anna", "anna")
        submit(page)
        page.fill("#f_servername", "Update flow test")
        submit(page)
        print("anna:", page.url)
        context.storage_state(path=STATE)
        browser.close()


async def first_visit():
    from playwright.async_api import async_playwright
    async with async_playwright() as playwright:
        browser, context = await new_context(playwright)
        # Slow the big files a little, so the progress can be seen (and photographed).
        async def slow(route):
            await asyncio.sleep(1.5)
            await route.continue_()
        await context.route(re.compile(r".*\.wasm$"), slow)
        page = await context.new_page()
        watch = Watch(context, page)
        modes = []
        await page.expose_function("noteMode", lambda mode: modes.append(mode))
        await page.add_init_script("""new MutationObserver(() => window.noteMode && window.noteMode(document.documentElement.getAttribute('data-hiki-loading')))
            .observe(document.documentElement, { attributes: true, attributeFilter: ['data-hiki-loading'] });""")
        await page.goto(ORIGIN + "/")
        await page.wait_for_function("(document.getElementById('hiki-loading-detail') || {}).textContent.includes(' of ')", timeout=30000)
        await page.screenshot(path=f"{TEST_DIR}/first-visit-progress.png")
        print("progress text:", await page.text_content("#hiki-loading-detail"))
        await started(page)
        await page.wait_for_timeout(1500)
        await page.screenshot(path=f"{TEST_DIR}/first-visit-started.png")
        # First run's "Pick a look": Skip, so the later screenshots show the app.
        await page.mouse.click(824, 683)
        await page.wait_for_timeout(1000)
        wasm = watch.fetched(".wasm")
        print("loading modes seen:", [mode for index, mode in enumerate(modes) if index == 0 or modes[index - 1] != mode])
        print("navigations:", watch.navigations, "(1 = the visit itself, no reload)")
        print("wasm fetched from the network:", len(wasm), sorted(set(wasm)), "(each once = no double download)")
        print("controlled:", await page.evaluate("navigator.serviceWorker.controller !== null"))
        await context.storage_state(path=STATE)
        await browser.close()


async def open_tab():
    from playwright.async_api import async_playwright
    async with async_playwright() as playwright:
        browser, context = await new_context(playwright)
        page = await context.new_page()
        await page.goto(ORIGIN + "/")
        await started(page)
        await follow_update_state(page)
        watch = Watch(context, page)
        deploy("open-tab")
        # What the socket's hello triggers when the server comes back with another webBuild (and the hourly check).
        await page.evaluate("window.hikiCheckForUpdate()")
        await wait_phase(page, "ready")
        await page.wait_for_timeout(1500)
        await page.screenshot(path=f"{TEST_DIR}/open-tab-toast.png")
        print("phases:", await page.evaluate("window.updatePhases.map((entry) => entry[0])"))
        print("fetched for the update:", sorted(set(watch.network)))
        before = watch.navigations
        # The toast's Reload (hiki-loader.js's hikiReloadNow, after the app flushed).
        async with page.expect_event("load", timeout=60000):
            await page.evaluate("window.hikiReloadNow()")
        await started(page)
        await page.wait_for_timeout(3000)
        print("reloads for the update:", watch.navigations - before)
        await page.wait_for_timeout(1500)
        print("now runs build:", await page.evaluate("caches.keys()"))
        await browser.close()


async def new_start():
    from playwright.async_api import async_playwright
    async with async_playwright() as playwright:
        browser, context = await new_context(playwright)
        page = await context.new_page()
        await page.goto(ORIGIN + "/")
        await started(page)
        await page.close()
        version = deploy("new-start")
        page = await context.new_page()
        # The start's timeline (for the report): the worker's events and when the app's script went in.
        await page.add_init_script("""(() => {
            const start = performance.now();
            window.startLog = [];
            const note = (text) => window.startLog.push(Math.round(performance.now() - start) + ' ms ' + text);
            navigator.serviceWorker.getRegistration('/').then((registration) => {
                if (!registration) return note('no registration');
                note('registration: installing ' + !!registration.installing + ', waiting ' + !!registration.waiting);
                registration.addEventListener('updatefound', () => {
                    note('updatefound');
                    const worker = registration.installing;
                    worker.addEventListener('statechange', () => note('worker ' + worker.state));
                });
            });
            navigator.serviceWorker.addEventListener('controllerchange', () => note('controllerchange'));
            new MutationObserver((records) => records.forEach((record) => record.addedNodes.forEach((node) => {
                if (node.tagName === 'SCRIPT' && /hiki\\.js$/.test(node.src)) note('hiki.js injected');
            }))).observe(document, { childList: true, subtree: true });
        })();""")
        watch = Watch(context, page)
        scripts = []
        page.on("request", lambda request: scripts.append(request.url) if request.url.endswith("/hiki.js") else None)
        await page.goto(ORIGIN + "/")
        await started(page)
        print("navigations for the start:", watch.navigations, "(1 = the start, 2 = start + the loader's switch before the app)")
        print("hiki.js loads:", len(scripts), "(1 = only the new build started)")
        print("fetched:", watch.network)
        print("start timeline:", await page.evaluate("window.startLog"))
        print("update() without a new build takes:", await page.evaluate(
            "navigator.serviceWorker.getRegistration('/').then(async (r) => { const t = performance.now(); await r.update(); return Math.round(performance.now() - t) + ' ms'; })"))
        print("registration now:", await page.evaluate(
            "navigator.serviceWorker.getRegistration('/').then((r) => ({ installing: !!r.installing, waiting: !!r.waiting }))"))
        active = await page.evaluate("caches.match('/__hiki-service-worker-meta', { cacheName: 'hiki-meta' }).then((r) => r.json()).then((m) => m.active)")
        print("active build:", active, "expected:", "hiki-app-" + version)
        await browser.close()


async def hidden():
    from playwright.async_api import async_playwright
    async with async_playwright() as playwright:
        browser, context = await new_context(playwright)
        page = await context.new_page()
        await page.goto(ORIGIN + "/")
        await started(page)
        await follow_update_state(page)
        watch = Watch(context, page)
        deploy("hidden")
        await page.evaluate("window.hikiCheckForUpdate()")
        await wait_phase(page, "ready")
        before = watch.navigations
        # The tab is hidden (playwright's tabs are always visible: the state is faked for the page).
        async with page.expect_event("load", timeout=60000):
            await page.evaluate("""() => {
                Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'hidden' });
                document.dispatchEvent(new Event('visibilitychange'));
            }""")
        await started(page)
        await page.wait_for_timeout(3000)
        print("reloads when hidden:", watch.navigations - before)
        await browser.close()


async def too_old():
    from playwright.async_api import async_playwright
    async with async_playwright() as playwright:
        browser, context = await new_context(playwright)
        page = await context.new_page()
        await page.goto(ORIGIN + "/")
        await started(page)
        await page.wait_for_timeout(3000)
        watch = Watch(context, page)
        deploy("too-old")
        body = json.dumps({"error": "upgradeRequired", "serverOpsVersion": 99, "serverVersion": "26.12.9.0", "serverReleaseDate": "2026-12-20", "minOpsVersion": 99})
        async def upgrade_required(route):
            await route.fulfill(status=426, content_type="application/json", body=body)
        await page.route(re.compile(r".*/api/v1/w/[^/]+/(feed|operations).*"), upgrade_required)
        # Offline and back: the app syncs again, is told 426 and stops with UpdateRequired; the dialog opens in Updating
        # and the page restarts once.
        await context.set_offline(True)
        await page.wait_for_timeout(3000)
        await context.set_offline(False)
        for _ in range(180):
            if watch.navigations > 0:
                break
            await page.wait_for_timeout(500)
        await page.screenshot(path=f"{TEST_DIR}/too-old-moment.png")
        await started(page)
        print("reloads for too old:", watch.navigations)
        await page.wait_for_timeout(8000)
        await page.screenshot(path=f"{TEST_DIR}/too-old-after-restart.png")
        print("reloads after the restart (loop guard: must stay 1):", watch.navigations)
        await browser.close()


if __name__ == "__main__":
    command = sys.argv[1]
    if command == "deploy":
        deploy(sys.argv[2] if len(sys.argv) > 2 else "manual")
    elif command == "setup":
        setup(sys.argv[2])
    else:
        asyncio.run({"first-visit": first_visit, "open-tab": open_tab, "new-start": new_start, "hidden": hidden, "too-old": too_old}[command]())
