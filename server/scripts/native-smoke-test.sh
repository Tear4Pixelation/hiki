#!/usr/bin/env bash
# TEMPORARY: end-to-end check of a built server binary (covers what Ktor's test engine can't on native, i.e.
# WebSockets, plus the real process: token file, auth, Host/Origin guard, push/pull/snapshot of real operations).
# Usage: native-smoke-test.sh [server command...]
# Default command: the linuxX64 release executable. For Windows under wine:
#   WINEDEBUG=-all native-smoke-test.sh wine server/build/bin/mingwX64/releaseExecutable/hiki-server.exe
set -euo pipefail

script_directory="$(cd "$(dirname "$0")" && pwd)"
if [[ $# -eq 0 ]]; then set -- "$script_directory/../build/bin/linuxX64/releaseExecutable/hiki-server.kexe"; fi
port="${HIKI_PORT:-18795}"
base_url="http://127.0.0.1:${port}"
data_directory="$(mktemp -d)"
# The server must create its data directory itself (mode 0700).
server_data_directory="$data_directory/data"

HIKI_PORT="$port" HIKI_DATA_DIR="$server_data_directory" "$@" > "$data_directory/server.log" 2>&1 &
server_pid=$!
trap 'kill "$server_pid" 2>/dev/null || true; wait "$server_pid" 2>/dev/null || true; rm -rf "$data_directory"' EXIT
for attempt in $(seq 1 400); do curl -s -o /dev/null "$base_url/api/v1/health" && break; sleep 0.05; done

fail() { echo "FAIL: $*"; echo "--- server log"; cat "$data_directory/server.log"; exit 1; }
expect_status() { # <expected status> <curl args...>
    local expected="$1"; shift
    local actual; actual=$(curl -s -o /dev/null -w '%{http_code}' "$@")
    [[ "$actual" == "$expected" ]] || fail "expected $expected, got $actual for $*"
}

token_file="$server_data_directory/server-token"
[[ -s "$token_file" ]] || fail "no token file"
token="$(tr -d '\n' < "$token_file")"
[[ ${#token} -eq 43 ]] || fail "token length ${#token}"
if [[ "$1" != "wine" ]]; then
    [[ "$(stat -c %a "$token_file")" == "600" ]] || fail "token file mode $(stat -c %a "$token_file")"
    [[ "$(stat -c %a "$server_data_directory")" == "700" ]] || fail "data directory mode"
fi
grep -q -- "$token" "$data_directory/server.log" && fail "the token appears in the log"
auth=(-H "Authorization: Bearer $token")
json=(-H "Content-Type: application/json")

[[ "$(curl -s "$base_url/api/v1/health")" == '{"status":"ok",'* ]] || fail "health"
expect_status 401 "$base_url/api/v1/operations"
expect_status 401 "$base_url/api/v1/operations?token=$token"
expect_status 401 -H "Authorization: Bearer wrong" "$base_url/api/v1/snapshot"
expect_status 200 "${auth[@]}" "$base_url/api/v1/operations"
expect_status 403 "${auth[@]}" -H "Host: evil.example:$port" "$base_url/api/v1/operations"
expect_status 403 "${auth[@]}" -H "Host: localhost:1" "$base_url/api/v1/operations"
expect_status 403 "${auth[@]}" "${json[@]}" -H "Origin: https://evil.example" -d '{"operations":[]}' "$base_url/api/v1/operations"
expect_status 200 "${auth[@]}" "${json[@]}" -H "Origin: http://localhost:$port" -d '{"operations":[]}' "$base_url/api/v1/operations"
expect_status 400 "${auth[@]}" "${json[@]}" -d '{"operations":[{"bad":1}]}' "$base_url/api/v1/operations"
expect_status 415 "${auth[@]}" -H "Content-Type: text/plain" -d '{"operations":[]}' "$base_url/api/v1/operations"
expect_status 409 "${auth[@]}" "${json[@]}" -H "Hiki-Ops-Version: 999" -d '{"operations":[]}' "$base_url/api/v1/operations"
head -c 1100000 /dev/zero | tr '\0' ' ' > "$data_directory/oversized.json"
expect_status 413 "${auth[@]}" "${json[@]}" --data-binary "@$data_directory/oversized.json" "$base_url/api/v1/operations"
expect_status 200 "$base_url/login"
expect_status 401 -H "Origin: http://127.0.0.1:$port" --data-urlencode "token=wrong" "$base_url/login"
login_headers="$(curl -s -D - -o /dev/null -H "Origin: http://127.0.0.1:$port" --data-urlencode "token=$token" "$base_url/login")"
[[ "$login_headers" == *" 303"* && "$login_headers" == *"HttpOnly; SameSite=Strict"* ]] || fail "login: $login_headers"
session_cookie="$(grep -i '^set-cookie:' <<< "$login_headers" | sed 's/^[^:]*: //; s/;.*//' | tr -d '\r')"
expect_status 200 -H "Cookie: $session_cookie" "$base_url/api/v1/operations"
expect_status 403 -H "Cookie: $session_cookie" "${json[@]}" -d '{"operations":[]}' "$base_url/api/v1/operations"

node --input-type=module - "$base_url" "$token" <<'EOF' || fail "operations, conflict copy, WebSocket, snapshot"
const [baseUrl, token] = process.argv.slice(2);
const headers = { "Content-Type": "application/json", "Authorization": `Bearer ${token}`, "Hiki-Ops-Version": "1" };
const fail = (...message) => { console.error(...message); process.exit(1); };
const createdAt = new Date().toISOString().replace(/\.\d+Z$/, "Z");
const device = () => ({ id: crypto.randomUUID(), next: 1 });
const operation = (deviceState, changes) =>
    ({ operationId: crypto.randomUUID(), deviceId: deviceState.id, deviceSequence: deviceState.next++, createdAt, changes });
const push = async (operations) => {
    const response = await fetch(baseUrl + "/api/v1/operations", { method: "POST", headers, body: JSON.stringify({ operations }) });
    if (!response.ok) fail("push", response.status, await response.text());
    return (await response.json()).results;
};

// WebSocket: no headers in Node's WebSocket, so it authenticates with its first message.
const socket = new WebSocket(baseUrl.replace("http", "ws") + "/api/v1/sync");
const messages = [];
socket.onmessage = (event) => messages.push(JSON.parse(event.data).latestSequence);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
socket.send(JSON.stringify({ token }));
await new Promise((resolve) => setTimeout(resolve, 300));

const laptop = device();
const phone = device();
const pageId = crypto.randomUUID();
const blockId = crypto.randomUUID();
let results = await push([operation(laptop, [
    { kind: "page.create", pageId, parentId: null, position: "a0", title: "Smoke" },
    { kind: "block.create", blockId, pageId, position: "a0", text: "draft" },
])]);
if (results[0].status !== "accepted" || results[0].serverSequence !== 1) fail("create", results);
results = await push([operation(phone, [{ kind: "block.editText", blockId, text: "phone", baseTextVersion: 1 }])]);
if (results[0].status !== "accepted") fail("phone edit", results);
results = await push([operation(laptop, [{ kind: "block.editText", blockId, text: "laptop", baseTextVersion: 1 }])]);
if (results[0].status !== "accepted" || results[0].serverSequence !== 3) fail("laptop edit", results);
const cycle = operation(laptop, [{ kind: "page.move", pageId, parentId: pageId, position: "a1" }]);
results = await push([cycle]);
if (results[0].status !== "rejected" || results[0].reason !== "cycle") fail("cycle", results);
results = await push([cycle]);
if (results[0].status !== "rejected") fail("resent rejection", results);
await new Promise((resolve) => setTimeout(resolve, 300));
if (messages[0] !== 0 || messages[messages.length - 1] !== 4) fail("websocket notifications", messages);
socket.close();

let page = await (await fetch(baseUrl + "/api/v1/operations?after=0", { headers })).json();
const copy = page.operations[3];
if (page.latestSequence !== 4 || copy.operation.changes[0].kind !== "block.create" || copy.operation.changes[0].text !== "⚠ Conflict copy: phone") {
    fail("conflict copy", JSON.stringify(page));
}

// Concurrent pushes are group-committed: sequences stay gap-free and every push gets its own results.
// Pulled operations are spliced from stored bytes: non-ASCII text must come back unchanged, with an exact length.
const text = "quote \" backslash \\ newline \n äöü € 😀";
const pushes = Array.from({ length: 40 }, () => {
    const pusher = device();
    return push([0, 1].map(() => operation(pusher, [{ kind: "block.create", blockId: crypto.randomUUID(), pageId, position: "a0", text }])));
});
const concurrent = (await Promise.all(pushes)).flat();
const sequences = concurrent.map((result) => result.serverSequence).sort((left, right) => left - right);
if (concurrent.some((result) => result.status !== "accepted") || sequences.some((sequence, index) => sequence !== index + 5)) {
    fail("concurrent pushes", JSON.stringify(concurrent));
}
const response = await fetch(baseUrl + "/api/v1/operations?after=4&limit=1000", { headers });
const bytes = new Uint8Array(await response.arrayBuffer());
if (String(bytes.length) !== response.headers.get("content-length")) fail("content-length", bytes.length, response.headers.get("content-length"));
page = JSON.parse(new TextDecoder().decode(bytes));
const wrongText = page.operations.filter((confirmed) => confirmed.operation.changes[0].text !== text);
if (page.operations.length !== 80 || page.hasMore || page.latestSequence !== 84 || wrongText.length > 0) {
    fail("spliced pull", page.operations.length, page.hasMore, page.latestSequence, wrongText.length);
}

const snapshot = (await (await fetch(baseUrl + "/api/v1/snapshot", { headers })).text()).trim().split("\n").map((line) => JSON.parse(line));
const header = snapshot[0].header;
const end = snapshot[snapshot.length - 1].end;
if (header.snapshotSequence !== 84 || end.pageCount !== 1 || end.blockCount !== 82 || snapshot.length !== 85) {
    fail("snapshot", JSON.stringify(header), JSON.stringify(end), snapshot.length);
}
EOF
echo "OK: token file, auth (bearer, cookie login, no query token), Host/Origin guard, strict JSON, limits, ops version," \
    "push/pull of real operations, rejection, conflict copy, WebSocket first-message auth + notify, concurrent push," \
    "spliced pull, snapshot"
