"""The spelling worker with the real engine in headless browsers: downloads German, checks a sentence, reloads offline
and checks again; German and English together; no request before the download. Prints times and memory.

    node tools/spelling-web/package.mjs --engine … --data … --languages de,en --out build/spelling-test
    python3 tools/spelling-web/browser_test.py build/spelling-test chromium webkit

With $SPELLING_TEST_OLD, the same languages packaged from an earlier version with another engine, it also updates from
that one. Offline means that the server is stopped. $SPELLING_TEST_PORT: another port than 18821.
Uses the newest installed browser if Playwright's own version of it isn't there.
"""
import glob
import json
import os
import subprocess
import sys
import tempfile
import time

from playwright.sync_api import sync_playwright

PORT = os.environ.get("SPELLING_TEST_PORT", "18821")
ADDRESS = f"http://localhost:{PORT}/"
SERVER = os.path.join(os.path.dirname(os.path.abspath(__file__)), "test-server.mjs")


class Server:
    def __init__(self, files):
        self.files = files
        self.start()

    def start(self, *options):
        self.process = subprocess.Popen(["node", SERVER, "--spelling", self.files, "--port", PORT, *options], stdout=subprocess.PIPE, text=True)
        assert self.process.stdout.readline().startswith("http"), "the test server did not start"

    def stop(self):
        self.process.kill()
        self.process.wait()

MEASURE_CHECK = """async ([text, code]) => {
    const start = performance.now();
    const matches = JSON.parse(await window.spelling.check(text, code));
    return { matches, milliseconds: Math.round(performance.now() - start), memory: Math.round(await window.spelling.memoryBytes() / 1e6) };
}"""


def open_page(context, requests, problems):
    page = context.new_page()
    page.on("request", lambda request: requests.append(request.url.removeprefix(ADDRESS)))
    page.on("console", lambda message: problems.append(message.text) if message.type in ("error", "warning") else None)
    page.on("pageerror", lambda failure: problems.append(str(failure)))
    page.goto(ADDRESS)
    page.wait_for_selector("html[data-ready]", state="attached")
    return page


def expect_correction(name, outcome, wanted):
    replacements = [match["replacements"][0] for match in outcome["matches"] if match["replacements"]]
    assert wanted in replacements, f"{name}: {json.dumps(outcome)}"
    print(f"  {name}: {outcome['milliseconds']} ms, engine memory {outcome['memory']} MB")


def data_requests(requests):
    return [address for address in requests if address.startswith("spelling/") and address != "spelling/manifest.json"]


def executable(browser_type):
    """None for Playwright's own, else $CHROMIUM or $WEBKIT, else the newest one in its cache."""
    if browser_type.name.upper() in os.environ:
        return os.environ[browser_type.name.upper()]
    if os.path.exists(browser_type.executable_path):
        return None
    patterns = {
        "chromium": "chromium_headless_shell-*/chrome-headless-shell-linux64/chrome-headless-shell",
        "webkit": "webkit-*/pw_run.sh",
    }
    return max(glob.glob(os.path.expanduser("~/.cache/ms-playwright/" + patterns[browser_type.name])))


def check_browser(playwright, name, server):
    browser_type = getattr(playwright, name)
    path = executable(browser_type)
    with tempfile.TemporaryDirectory(dir="build") as profile:
        requests, problems = [], []
        context = browser_type.launch_persistent_context(profile, headless=True, executable_path=path)
        print(f"{name} {context.browser.version if context.browser else ''}")
        page = open_page(context, requests, problems)
        assert data_requests(requests) == [], "nothing may be fetched before the download"
        size = page.evaluate("window.spelling.states.de.bytes")
        start = time.monotonic()
        assert page.evaluate("window.spelling.download('de')") is True
        print(f"  download, unpack, store German ({size / 1e6:.1f} MB): {time.monotonic() - start:.1f} s")
        expect_correction("first check after the download", page.evaluate(MEASURE_CHECK, ["Ich sehe den Frau.", "de"]), "die Frau")
        page.close()
        context.close()

        # A new browser process on the same profile, as after closing Safari.
        context = browser_type.launch_persistent_context(profile, headless=True, executable_path=path)
        requests.clear()
        page = open_page(context, requests, problems)
        assert problems == [], problems
        server.stop()
        page.close()
        page = open_page(context, requests, problems)
        expect_correction("second start, offline", page.evaluate(MEASURE_CHECK, ["Ich sehe den Frau.", "de"]), "die Frau")
        expect_correction("another check", page.evaluate(MEASURE_CHECK, ["Ich sehe den Frau!", "de"]), "die Frau")
        expect_correction("a misspelled word", page.evaluate(MEASURE_CHECK, ["Das ist ein Satz mit einem Feler.", "de"]), "Fehler")
        detected = page.evaluate("window.spelling.detect('Das ist ein ganz normaler deutscher Satz über das Wetter.', ['en', 'de'])")
        assert detected == "de", detected
        assert page.evaluate("window.spelling.download('en')") is False, "offline"
        assert page.evaluate("window.spelling.states.en.state") == "failed"
        server.start()
        assert data_requests(requests)[0].endswith("en_tokenizer.bin"), requests
        assert page.evaluate("window.spelling.download('en')") is True
        page.evaluate("window.spelling.release()")
        expect_correction("German after release", page.evaluate(MEASURE_CHECK, ["Ich sehe den Frau.", "de"]), "die Frau")
        expect_correction("German and English", page.evaluate(MEASURE_CHECK, ["This is a apple.", "en"]), "an")
        page.evaluate("window.spelling.release()")
        expect_correction("English alone", page.evaluate(MEASURE_CHECK, ["This is a apple.", "en"]), "an")
        page.evaluate("window.spelling.remove('de')")
        assert page.evaluate("window.spelling.states.de.state") == "notDownloaded"
        page.reload()
        page.wait_for_selector("html[data-ready]", state="attached")
        assert page.evaluate("window.spelling.states.de.state") == "notDownloaded"
        unexpected = [problem for problem in problems if "Hiki: spelling:" not in problem and "Failed to load resource" not in problem and "ERR_CONNECTION_REFUSED" not in problem]
        print(f"  other console messages: {unexpected}")
        context.close()


def wait_until(page, condition):
    # Not page.wait_for_function: the page's Content-Security-Policy forbids it.
    for _ in range(600):
        if page.evaluate(condition):
            return
        page.wait_for_timeout(50)
    raise AssertionError("never: " + condition)


def check_cancelling(playwright, name, server):
    browser_type = getattr(playwright, name)
    server.stop()
    server.start("--rate", "400")
    with tempfile.TemporaryDirectory(dir="build") as profile:
        context = browser_type.launch_persistent_context(profile, headless=True, executable_path=executable(browser_type))
        requests, problems = [], []
        page = open_page(context, requests, problems)
        page.evaluate("void (window.download = window.spelling.download('de'))")
        wait_until(page, "window.spelling.states.de.fraction > 0.2")
        page.evaluate("window.spelling.cancel('de')")
        assert page.evaluate("window.download") is False
        line = server.process.stdout.readline().strip()
        assert line.startswith("broken off /spelling/"), line
        count = len(requests)
        page.wait_for_timeout(1000)
        assert len(requests) == count, requests
        assert page.evaluate("window.spelling.states.de.state") == "notDownloaded"
        print(f"  cancelled: the server says '{line}'")
        context.close()
    server.stop()
    server.start()


def check_update(playwright, name, server, old_files):
    browser_type = getattr(playwright, name)
    new_files = server.files
    german, english = ["Ich sehe den Frau.", "de"], ["This is a apple.", "en"]
    with tempfile.TemporaryDirectory(dir="build") as profile:
        requests, problems = [], []
        server.stop()
        server.files = old_files
        server.start()
        context = browser_type.launch_persistent_context(profile, headless=True, executable_path=executable(browser_type))
        page = open_page(context, requests, problems)
        assert page.evaluate("Promise.all(['de', 'en'].map((code) => window.spelling.download(code)))") == [True, True]
        page.close()
        server.stop()
        server.files = new_files
        server.start("--rate", "2000")
        requests.clear()
        page = open_page(context, requests, problems)
        engines = "window.spelling.records.get('%s').engine.sha256"
        old_engine = page.evaluate(engines % "de")
        expect_correction("old German, new server", page.evaluate(MEASURE_CHECK, german), "die Frau")
        assert data_requests(requests) == [], "nothing without being asked"
        assert page.evaluate("Object.keys(window.spelling.updates).sort()") == ["de", "en"]
        page.evaluate("void (window.update = window.spelling.update('de'))")
        wait_until(page, "window.spelling.updates.de.fraction > 0.3")
        # A new worker, in the middle of the update.
        page.evaluate("window.spelling.release()")
        expect_correction("old German during its update", page.evaluate(MEASURE_CHECK, german), "die Frau")
        assert page.evaluate("window.spelling.states.de.state") == "ready"
        assert page.evaluate("window.update") is True
        assert page.evaluate(engines % "de") != old_engine and page.evaluate(engines % "en") == old_engine
        expect_correction("new German", page.evaluate(MEASURE_CHECK, german), "die Frau")
        expect_correction("old English beside it", page.evaluate(MEASURE_CHECK, english), "an")
        assert page.evaluate("Object.keys(window.spelling.updates)") == ["en"]
        assert problems == [], problems
        context.close()
    server.stop()
    server.start()


server = Server(sys.argv[1])
try:
    with sync_playwright() as playwright:
        for browser_name in sys.argv[2:] or ["chromium"]:
            check_browser(playwright, browser_name, server)
            check_cancelling(playwright, browser_name, server)
            if "SPELLING_TEST_OLD" in os.environ:
                check_update(playwright, browser_name, server, os.environ["SPELLING_TEST_OLD"])
finally:
    server.stop()
print("ok")
