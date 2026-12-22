"""Real-browser RTC test driver for Hiki (tools/rtc-browser-test/README.md): Anna, Ben and Cleo, one headless Chromium
context each, typing live on shared pages. No passwords in here.

Environment:
  HIKI_TEST_PASSWORDS  JSON file {"admin", "anna", "ben", "cleo"} (generate it yourself, chmod 600, scratch dir only)
  HIKI_TEST_DIR        scratch dir: session states, screenshots
  HIKI_DATA            the server's data dir (for the sqlite state)
  HIKI_SERVER_PORT     server = Anna's origin (default 18790); HIKI_PROXY_PORT origin_proxy.py: Ben on 127.0.0.1, Cleo on
                       cleo.localhost (default 18791); HIKI_DRIVER_PORT this driver's control port (default 18795)
  CHROMIUM             default /usr/bin/chromium
  HIKI_TRACE_FILE      optional: every page's console lines are appended to this file

Commands:
  setup <setup-link>          admin (2FA skipped), owner Anna, open sign-up, Ben and Cleo signed up via the proxy; Anna's
                              app opened once (creates her workspace); "Projects" shared Can edit with both (Ben's/Cleo's first row)
  serve                       keep the 3 contexts open (look picker skipped, Ben/Cleo open Shared with me → workspace);
                              POST /run {"tracks": {person: [steps]}} runs each person's steps in order, persons in parallel
  run '<tracks json>'         send tracks
  state <title> [since] [--deltas]   the page's live blocks and the ops after `since` (sqlite, read-only)
  scenario <name> ...         (1a, 1b, 1c on HIKI_SCENARIO_PAGE, default Projects, after open-projects)
                              1a | 1b | 1c <last-row> | 2 <last-row> <tag> | 3 <last-row> | 4 <last-row> | 5 <last-row>
                              | bursts <last-row> <count> <page-title> | open-projects
Steps: ["type", text, delay_ms], ["press", key], ["click", x, y], ["shot", name], ["eval", js], ["reload"], ["sleep", s],
["console", n], ["caret"] (text of the block holding the caret via Ctrl+A/Ctrl+C; "NO-FOCUS" = no focused editor).
Rows on a page: y = 148 + 30 * index for single-line blocks (1200x800 viewport). Compose renders to a canvas, so visible
text is read with ["caret"] after clicking a row, or from screenshots.
"""
import asyncio
import glob
import json
import os
import sqlite3
import sys
import time
import urllib.request
from collections import Counter

SERVER_PORT = int(os.environ.get("HIKI_SERVER_PORT", "18790"))
PROXY_PORT = int(os.environ.get("HIKI_PROXY_PORT", "18791"))
DRIVER_PORT = int(os.environ.get("HIKI_DRIVER_PORT", "18795"))
TEST_DIR = os.environ.get("HIKI_TEST_DIR", os.getcwd())
ALL_ORIGINS = {
    "anna": f"http://localhost:{SERVER_PORT}",
    "ben": f"http://127.0.0.1:{PROXY_PORT}",
    "cleo": f"http://cleo.localhost:{PROXY_PORT}",
}
# HIKI_PEOPLE=anna: serve opens only Anna's tab (the "one tab alone" case); setup always creates all three.
ORIGINS = {person: origin for person, origin in ALL_ORIGINS.items() if person in os.environ.get("HIKI_PEOPLE", "anna,ben,cleo").split(",")}
CHROMIUM = os.environ.get("CHROMIUM", "/usr/bin/chromium")
# HIKI_TRACE_FILE: every console line of every page is appended there (with the time and the person).
TRACE_FILE = os.environ.get("HIKI_TRACE_FILE")
CHROMIUM_ARGS = ["--host-resolver-rules=MAP cleo.localhost 127.0.0.1", "--renderer-process-limit=4",
                 "--enable-unsafe-swiftshader", "--use-angle=swiftshader"]
VIEWPORT = {"width": 1200, "height": 800}
LOOK_PICKER_SKIP = (824, 683)
# Sidebar rows; HIKI_SIDEBAR_SHIFT moves them (-42 on 26.11.3.x, whose sidebar has no Inbox row at the top).
SIDEBAR_SHIFT = int(os.environ.get("HIKI_SIDEBAR_SHIFT", "0"))
SHARED_WORKSPACE_ROW = (79, 390 + SIDEBAR_SHIFT)
SHARED_WORKSPACE_OPEN = (80, 438 + SIDEBAR_SHIFT)
NEW_BANNER_GOT_IT = (1128, 87)
RIGHT = ["press", "ArrowRight"]
LEFT = ["press", "ArrowLeft"]


def state_path(person):
    return f"{TEST_DIR}/{person}_state.json"


def row(index):
    return 148 + 30 * index


# ---------------------------------------------------------------- setup


def setup(link):
    from playwright.sync_api import sync_playwright

    secrets = json.load(open(os.environ["HIKI_TEST_PASSWORDS"]))
    data_dir = os.environ["HIKI_DATA"]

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
        page.fill("#f_servername", "RTC browser test")
        page.check("input[name=signupOpen]", force=True)
        submit(page)
        print("anna:", page.url)
        page.goto(ALL_ORIGINS["anna"] + "/")
        time.sleep(15)
        context.storage_state(path=state_path("anna"))
        for username, display_name in (("ben", "Ben"), ("cleo", "Cleo")):
            other = browser.new_context()
            other_page = other.new_page()
            other_page.goto(ALL_ORIGINS[username] + "/signup")
            fill_account(other_page, display_name, username)
            submit(other_page, "button[type=submit]:has-text('Create account')")
            submit(other_page, "text=Skip for now")
            print(username + ":", other_page.url)
            other.storage_state(path=state_path(username))
            other.close()
        users = dict(sqlite3.connect(f"file:{data_dir}/accounts.db?mode=ro", uri=True).execute("select username, id from users").fetchall())
        workspace_id = anna_workspace(data_dir, users["anna"])
        database = sqlite3.connect(f"file:{data_dir}/workspaces/{workspace_id}.db?mode=ro", uri=True)
        for title in ("Projects",):
            page_id = database.execute("select id from pages where title=? and parent_id is null", (title,)).fetchone()[0]
            for username in ("ben", "cleo"):
                answer = page.evaluate(
                    """async ([path]) => { const r = await fetch(path, {method: 'PUT', credentials: 'same-origin',
                        headers: {'Content-Type': 'application/json'}, body: JSON.stringify({level: 'edit'})});
                        return r.status + ' ' + await r.text(); }""",
                    [f"/api/v1/w/{workspace_id}/pages/{page_id}/access/{users[username]}"],
                )
                print("share", title, username, answer)
        print("WORKSPACE", workspace_id)
        browser.close()


def anna_workspace(data_dir, anna_id):
    accounts = sqlite3.connect(f"file:{data_dir}/accounts.db?mode=ro", uri=True)
    try:
        rows = accounts.execute("select workspace_id from workspace_index where user_id=? and relation='member'", (anna_id,)).fetchall()
        if len(rows) == 1:
            return rows[0][0]
    except sqlite3.OperationalError:
        pass
    for database_path in glob.glob(f"{data_dir}/workspaces/*.db"):
        database = sqlite3.connect(f"file:{database_path}?mode=ro", uri=True)
        if ("u:" + anna_id,) in database.execute("select distinct author_id from devices").fetchall():
            return os.path.basename(database_path)[:-3]
    raise LookupError("Anna's workspace")


# ---------------------------------------------------------------- driver


async def serve():
    from aiohttp import web
    from playwright.async_api import async_playwright

    pages = {}
    consoles = {person: [] for person in ORIGINS}
    caret_lock = asyncio.Lock()
    os.makedirs(f"{TEST_DIR}/shots", exist_ok=True)

    async def run_step(person, step):
        page = pages[person]
        kind = step[0]
        if kind == "type":
            await page.keyboard.type(step[1], delay=step[2] if len(step) > 2 else 60)
        elif kind == "press":
            await page.keyboard.press(step[1])
        elif kind == "click":
            await page.mouse.click(step[1], step[2])
        elif kind == "shot":
            await page.screenshot(path=f"{TEST_DIR}/shots/{step[1]}.png")
            return f"shots/{step[1]}.png"
        elif kind == "eval":
            return await page.evaluate(step[1])
        elif kind == "reload":
            await page.reload()
        elif kind == "sleep":
            await asyncio.sleep(step[1])
        elif kind == "console":
            return consoles[person][-step[1]:]
        elif kind == "caret":
            # One person at a time: the browser's contexts share one clipboard (two at once read the same text).
            async with caret_lock:
                await page.evaluate("navigator.clipboard.writeText('NO-FOCUS')")
                await page.keyboard.press("Control+a")
                await page.keyboard.press("Control+c")
                await asyncio.sleep(0.3)
                text = await page.evaluate("navigator.clipboard.readText()")
                await page.keyboard.press("ArrowRight")
            return "CARET-BLOCK: " + json.dumps(text)
        return None

    async def run_track(person, steps):
        results = []
        for step in steps:
            try:
                results.append([time.strftime("%H:%M:%S"), step[0], await run_step(person, step)])
            except Exception as error:
                results.append([time.strftime("%H:%M:%S"), step[0], "ERROR " + str(error)[:300]])
                break
        return results

    async def handle_run(request):
        tracks = (await request.json())["tracks"]
        outputs = await asyncio.gather(*(run_track(person, steps) for person, steps in tracks.items()))
        return web.json_response(dict(zip(tracks.keys(), outputs)))

    async with async_playwright() as playwright:
        browser = await playwright.chromium.launch(executable_path=CHROMIUM, args=CHROMIUM_ARGS)
        for person, origin in ORIGINS.items():
            context = await browser.new_context(storage_state=state_path(person), viewport=VIEWPORT)
            await context.grant_permissions(["clipboard-read", "clipboard-write"], origin=origin)
            page = await context.new_page()

            def on_console(message, person=person):
                if TRACE_FILE:
                    with open(TRACE_FILE, "a") as trace:
                        trace.write(f"{time.time():.3f} {person} {message.text}\n")
                if message.type in ("error", "warning") and "bluetooth" not in message.text:
                    consoles[person].append(time.strftime("%H:%M:%S ") + message.type + " " + message.text[:300])

            page.on("console", on_console)
            await page.goto(origin + "/")
            pages[person] = page
        await asyncio.sleep(15)
        for person, page in pages.items():
            await page.mouse.click(*LOOK_PICKER_SKIP)
            await asyncio.sleep(1)
            if person != "anna":
                await page.mouse.click(*SHARED_WORKSPACE_ROW)
                await asyncio.sleep(1)
                await page.mouse.click(*SHARED_WORKSPACE_OPEN)
                await asyncio.sleep(6)
                await page.mouse.click(*NEW_BANNER_GOT_IT)
        app = web.Application()
        app.router.add_post("/run", handle_run)
        runner = web.AppRunner(app)
        await runner.setup()
        await web.TCPSite(runner, "127.0.0.1", DRIVER_PORT).start()
        print("ready", flush=True)
        await asyncio.Event().wait()


def run(tracks, quiet=False):
    request = urllib.request.Request(
        f"http://127.0.0.1:{DRIVER_PORT}/run", data=json.dumps({"tracks": tracks}).encode(),
        headers={"Content-Type": "application/json"}, method="POST",
    )
    with urllib.request.urlopen(request, timeout=900) as response:
        results = json.load(response)
    if not quiet:
        for person, steps in results.items():
            for step in steps:
                if step[2] is not None:
                    print(person, step[0], step[1], json.dumps(step[2])[:1500])
    return results


# ---------------------------------------------------------------- server state


def state(title, since=0, show_deltas=False):
    data_dir = os.environ["HIKI_DATA"]
    users_database = sqlite3.connect(f"file:{data_dir}/accounts.db?mode=ro", uri=True)
    users = dict(users_database.execute("select 'u:' || id, username from users").fetchall())
    anna_id = users_database.execute("select id from users where username='anna'").fetchone()[0]
    database = sqlite3.connect(f"file:{data_dir}/workspaces/{anna_workspace(data_dir, anna_id)}.db?mode=ro", uri=True)
    try:
        authors = dict(database.execute("select device_id, author_id from devices").fetchall())
    except sqlite3.OperationalError:
        authors = {}
    page = database.execute("select id from pages where title=? and deleted=0", (title,)).fetchone()[0]
    print("BLOCKS")
    for block_id, position, text in database.execute("select id, position, text from blocks where page_id=? and deleted=0 order by position, id", (page,)):
        print(f"  {block_id[-6:]} {position:>6} {text!r}")
    kinds = Counter()
    last = since
    for sequence, operation_json in database.execute("select server_sequence, operation_json from operations where server_sequence > ? order by server_sequence", (since,)):
        last = sequence
        operation = json.loads(operation_json)
        who = users.get(authors.get(operation["deviceId"]), "?")
        for change in operation["changes"]:
            kind = change["kind"]
            kinds[kind] += 1
            if kind == "block.textDelta":
                if show_deltas:
                    delta = change["delta"]
                    inserts = [(item["text"], item["id"]["clock"], (item["originLeft"] or {}).get("clock"), (item["originRight"] or {}).get("clock")) for item in delta["inserts"]]
                    print(f"  {sequence} {who} DELTA {change['blockId'][-6:]} ins={inserts} dels={delta['deletes']}")
                continue
            detail = {key: (value[-6:] if isinstance(value, str) and len(value) == 36 else value) for key, value in change.items() if key != "kind"}
            print(f"  {sequence} {who} {kind} {json.dumps(detail, ensure_ascii=False)[:200]}")
    print("KINDS", dict(kinds), "LAST", last, "REJECTED", database.execute("select count(*) from rejected_operations").fetchone()[0])
    return last


def last_sequence():
    data_dir = os.environ["HIKI_DATA"]
    anna_id = sqlite3.connect(f"file:{data_dir}/accounts.db?mode=ro", uri=True).execute("select id from users where username='anna'").fetchone()[0]
    database = sqlite3.connect(f"file:{data_dir}/workspaces/{anna_workspace(data_dir, anna_id)}.db?mode=ro", uri=True)
    return database.execute("select coalesce(max(server_sequence), 0) from operations").fetchone()[0]


# ---------------------------------------------------------------- scenarios


def read_rows(rows):
    steps = [["press", "Escape"]]
    for index in rows:
        steps += [["click", 1000, row(index)], ["caret"]]
    run({person: steps for person in ORIGINS})


def scenario(name, args):
    since = last_sequence()
    # The page 1a/1b/1c work on, open in all three tabs (setup shares only Projects: run open-projects first).
    title = os.environ.get("HIKI_SCENARIO_PAGE", "Projects")
    if name == "1a":  # Anna splits at "four |five" while Ben types before (after "two") and Cleo after (at the end).
        run({"anna": [["click", 1000, row(0)], ["sleep", 1], ["type", "one two three four five six seven eight", 80], ["sleep", 3]]})
        since = last_sequence()
        run({person: [["click", 1000, row(0)], ["press", "End"]] for person in ORIGINS})
        run({
            "anna": [LEFT] * 20 + [["sleep", 1.5], ["press", "Enter"], ["sleep", 7]],
            "ben": [["press", "Home"]] + [RIGHT] * 7 + [["type", " BEN-before", 150], ["sleep", 5], ["caret"]],
            "cleo": [["type", " CLEO-after", 150], ["sleep", 5], ["caret"]],
        })
    elif name == "1b":  # Anna splits row 1 after "six " while Ben types at its end and Cleo after "five".
        run({person: [["click", 1000, row(1)], ["sleep", 0.3]] for person in ORIGINS})
        run({
            "anna": [["press", "Home"]] + [RIGHT] * 9 + [["sleep", 0.8], ["press", "Enter"], ["sleep", 8]],
            "ben": [["press", "End"], ["type", " ben-tail-after-split", 150], ["sleep", 5], ["caret"]],
            "cleo": [["press", "Home"]] + [RIGHT] * 4 + [["type", " cleo-before-split", 150], ["sleep", 5], ["caret"]],
        })
    elif name == "1c":  # two people: Anna splits a new block while Ben types at its end.
        last = int(args[0])
        run({"anna": [["press", "Escape"], ["click", 1000, row(last)], ["press", "End"], ["press", "Enter"], ["type", "alpha beta gamma delta epsilon zeta", 80], ["sleep", 3]]})
        since = last_sequence()
        run({person: [["click", 1000, row(last + 1)], ["sleep", 0.3]] for person in ["anna", "ben"]})
        run({
            "anna": [["press", "Home"]] + [RIGHT] * 11 + [["sleep", 0.8], ["press", "Enter"], ["sleep", 8]],
            "ben": [["press", "End"], ["type", " ben-typing-after-split-point", 150], ["sleep", 5], ["caret"]],
        })
    elif name == "open-projects":
        run({
            "anna": [["press", "Escape"], ["click", 68, 310 + SIDEBAR_SHIFT], ["sleep", 3], ["click", 600, 140], ["sleep", 1], ["type", "projects seed", 80], ["sleep", 2], ["shot", "anna_projects"]],
            # Since 26.12.1.0 the "shared pages with you" banner shows on the shared page itself: "Got it" (empty space
            # when there is none), or every row sits 64 px lower.
            "ben": [["press", "Escape"], ["click", 68, 226 + SIDEBAR_SHIFT], ["sleep", 3], ["click", *NEW_BANNER_GOT_IT], ["sleep", 1]],
            "cleo": [["press", "Escape"], ["click", 68, 226 + SIDEBAR_SHIFT], ["sleep", 3], ["click", *NEW_BANNER_GOT_IT], ["sleep", 1], ["shot", "cleo_projects"]],
        })
        title = "Projects"
    elif name == "2":  # Ben merges a block (Backspace at its start) while Cleo types at its end; then Cleo's focus.
        last, tag = int(args[0]), args[1]
        title = "Projects"
        run({"anna": [["press", "Escape"], ["click", 1000, row(last)], ["press", "End"], ["press", "Enter"], ["type", f"target {tag}", 80], ["press", "Enter"], ["type", f"merged away {tag}", 80], ["sleep", 3]]})
        since = last_sequence()
        run({person: [["click", 1000, row(last + 2)], ["sleep", 0.3]] for person in ["ben", "cleo"]})
        run({
            "ben": [["press", "Home"], ["sleep", 0.8], ["press", "Backspace"], ["sleep", 8]],
            "cleo": [["press", "End"], ["type", f" cleo-typing-in-merged-away-{tag}", 150], ["sleep", 4], ["caret"], ["press", "End"], ["type", "XYZ", 100], ["sleep", 3]],
        })
    elif name == "3":  # two merges of the same block, twice (Backspace+Backspace, Delete+Backspace).
        last = int(args[0])
        title = "Projects"
        run({"anna": [["press", "Escape"], ["click", 1000, row(last)], ["press", "End"], ["press", "Enter"], ["type", "third X", 80], ["press", "Enter"], ["type", "fourth Y", 80], ["sleep", 3]]})
        run({"ben": [["click", 1000, row(last + 2)], ["press", "Home"]], "cleo": [["click", 1000, row(last + 2)], ["press", "Home"]]})
        run({"ben": [["sleep", 0.5], ["press", "Backspace"], ["sleep", 5]], "cleo": [["sleep", 0.5], ["press", "Backspace"], ["sleep", 5]]})
        run({"anna": [["click", 1000, row(last + 1)], ["press", "End"], ["press", "Enter"], ["type", "fifth Z", 80], ["press", "Enter"], ["type", "sixth W", 80], ["sleep", 3]]})
        run({"anna": [["click", 1000, row(last + 2)], ["press", "End"]], "ben": [["click", 1000, row(last + 3)], ["press", "Home"]]})
        run({"anna": [["sleep", 0.5], ["press", "Delete"], ["sleep", 5]], "ben": [["sleep", 0.5], ["press", "Backspace"], ["sleep", 5]]})
        read_rows([last + 1, last + 2])
    elif name == "4":  # undo after a split (Ben types in between), then undo after a merge (Cleo types in between).
        last = int(args[0])
        title = "Projects"
        run({"anna": [["press", "Escape"], ["click", 1000, row(last)], ["press", "End"], ["press", "Enter"], ["type", "undo alpha beta gamma delta", 80], ["sleep", 2], ["press", "Home"], ["sleep", 0.3]] + [RIGHT] * 11 + [["press", "Enter"], ["sleep", 3]]})
        run({"ben": [["click", 1000, row(last + 2)], ["press", "End"], ["type", " BEN", 120], ["sleep", 3]]})
        run({"anna": [["press", "Control+z"], ["sleep", 4]]})
        run({"anna": [["click", 1000, row(last + 1)], ["press", "End"], ["press", "Enter"], ["type", "merge target", 80], ["press", "Enter"], ["type", "merged away part", 80], ["sleep", 2], ["press", "Home"], ["sleep", 0.5], ["press", "Backspace"], ["sleep", 3]]})
        run({"cleo": [["click", 1000, row(last + 2)], ["press", "End"], ["type", " CLEO", 120], ["sleep", 3]]})
        run({"anna": [["press", "Control+z"], ["sleep", 4]]})
        read_rows([last + 1, last + 2, last + 3])
    elif name == "5":  # Ben: Enter, typing, Enter, "xyz", reload 150 ms / 400 ms after the last key.
        last = int(args[0])
        title = "Projects"
        for delay, tag in ((0.15, "d150"), (0.4, "d400")):
            run({"ben": [["press", "Escape"], ["click", 1000, row(last)], ["press", "End"], ["press", "Enter"], ["type", f"reload {tag}", 80], ["sleep", 1.5], ["press", "Enter"], ["type", "xyz", 60], ["sleep", delay], ["reload"], ["sleep", 20], ["press", "Escape"]]})
            last += 2
    elif name == "typing":  # Anna: <bursts> lines at 30 ms/char and <lines> lines at 70 ms/char, each its own block.
        last, bursts, lines, title = int(args[0]), int(args[1]), int(args[2]), args[3]
        expected = [(f"burst {i} quick brown fox jumps over the lazy dog", 30) for i in range(1, bursts + 1)]
        expected += [(f"line {i} pack my box with five dozen liquor jugs", 70) for i in range(1, lines + 1)]
        steps = [["press", "Escape"], ["click", 1000, row(last)], ["press", "End"]]
        for text, delay in expected:
            steps += [["press", "Enter"], ["sleep", 1], ["type", text, delay], ["sleep", 1.5]]
        steps += [["press", "Enter"], ["sleep", 1], ["type", "end marker", 70], ["sleep", 5]]
        run({"anna": steps})
        damage_report(title, since, [text for text, _ in expected])
        return
    elif name == "bursts":  # Anna: 6x Enter + 80 ms/char, then <count> bursts at 30 ms/char, each in its own block.
        last, count, title = int(args[0]), int(args[1]), args[2]
        steps = [["press", "Escape"], ["click", 1000, row(last)], ["press", "End"]]
        for trial in range(1, 7):
            steps += [["press", "Enter"], ["type", f"merged away part {trial}", 80], ["sleep", 1.5]]
        for burst in range(1, count + 1):
            steps += [["press", "Enter"], ["sleep", 1], ["type", f"burst {burst} quick brown fox jumps over the lazy dog", 30], ["sleep", 1.5]]
        steps += [["press", "Enter"], ["type", "after bursts", 80], ["sleep", 4]]
        run({"anna": steps})
    state(title, since)


def damage_report(title, since, expected):
    """Damaged/total per speed, the damaged texts, and one damaged multi-insert delta (clock, originLeft, originRight)."""
    data_dir = os.environ["HIKI_DATA"]
    users_database = sqlite3.connect(f"file:{data_dir}/accounts.db?mode=ro", uri=True)
    anna_id = users_database.execute("select id from users where username='anna'").fetchone()[0]
    database = sqlite3.connect(f"file:{data_dir}/workspaces/{anna_workspace(data_dir, anna_id)}.db?mode=ro", uri=True)
    page = database.execute("select id from pages where title=? and deleted=0", (title,)).fetchone()[0]
    blocks = database.execute("select id, text from blocks where page_id=? and deleted=0", (page,)).fetchall()
    texts = {text for _, text in blocks}
    by_prefix = {}
    for block_id, text in blocks:
        by_prefix.setdefault(text.split(" quick")[0].split(" pack")[0], (block_id, text))
    for kind in ("burst", "line"):
        group = [text for text in expected if text.startswith(kind)]
        damaged = [text for text in group if text not in texts]
        print(f"DAMAGE {kind}: {len(damaged)}/{len(group)}")
        for text in damaged:
            found = next((t for _, t in blocks if t.startswith(text.split(" ")[0] + " " + text.split(" ")[1] + " ")), None)
            print(f"   expected {text!r} got {found!r}")
    end = [t for _, t in blocks if "marker" in t]
    print("END BLOCK", end)
    shown = 0
    for sequence, operation_json in database.execute("select server_sequence, operation_json from operations where server_sequence > ? order by server_sequence", (since,)):
        for change in json.loads(operation_json)["changes"]:
            if change["kind"] != "block.textDelta" or len(change["delta"]["inserts"]) < 2 or shown >= 2:
                continue
            inserts = change["delta"]["inserts"]
            wrong = any((item["originLeft"] or {}).get("clock") != previous["id"]["clock"] + len(previous["text"]) - 1 for previous, item in zip(inserts, inserts[1:]))
            if wrong:
                shown += 1
                print(f"  MISANCHORED seq {sequence} block {change['blockId'][-6:]}:", [(item["text"], item["id"]["clock"], (item["originLeft"] or {}).get("clock"), (item["originRight"] or {}).get("clock")) for item in inserts])


if __name__ == "__main__":
    command = sys.argv[1]
    if command == "setup":
        setup(sys.argv[2])
    elif command == "serve":
        asyncio.run(serve())
    elif command == "run":
        run(json.loads(sys.argv[2]))
    elif command == "state":
        state(sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3].isdigit() else 0, "--deltas" in sys.argv)
    elif command == "scenario":
        scenario(sys.argv[2], sys.argv[3:])
