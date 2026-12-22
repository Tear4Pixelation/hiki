// RAM of the server under simulated sessions and a large workspace (accounts.md A37, M8.10). Linux only (/proc).
// Usage: node measure-ram.mjs <server executable> [port]   (Node >= 22: global fetch and WebSocket)
// Starts the server in local mode on a fresh data directory, then measures its RSS (VmRSS; peak = the highest of
// samples every 50 ms, plus the kernel's VmHWM at the end):
//   1. idle after start;
//   2. 1, 10 and 50 simulated sessions, each a device that opens the sync socket (first-message token, subscribed to the
//      workspace), fetches a full feed and pushes 5 operations (a page and 4 blocks), all sessions at once;
//      the sockets stay open while the next step adds more (1 → 10 → 50 open at the end);
//   3. a large workspace: 10,000 pages and 20,000 blocks pushed in batches of 100, then 10 full feeds of it at once,
//      then the RSS 10 s later.
// Prints one JSON object. Local mode applies no DoS limits (A35), so nothing here is throttled.
import { spawn } from "node:child_process";
import { mkdtempSync, readdirSync, readFileSync, rmSync, statSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const executable = process.argv[2];
const port = Number(process.argv[3] ?? 18797);
if (!executable) throw new Error("usage: node measure-ram.mjs <server executable> [port]");
const baseUrl = `http://127.0.0.1:${port}`;
const dataDirectory = mkdtempSync(join(tmpdir(), "hiki-ram-"));
const server = spawn(executable, [], { env: { ...process.env, HIKI_PORT: String(port), HIKI_DATA_DIR: dataDirectory }, stdio: "ignore" });
const sleep = (millis) => new Promise((resolve) => setTimeout(resolve, millis));

function statusKb(key) {
    const line = readFileSync(`/proc/${server.pid}/status`, "utf8").split("\n").find((it) => it.startsWith(key + ":"));
    return Number(line.split(/\s+/)[1]);
}
const rssMb = () => Math.round(statusKb("VmRSS") / 102.4) / 10;

/** Runs [work] while sampling the RSS; returns the peak sampled RSS in MB. */
async function peakDuring(work) {
    let peak = rssMb();
    const sampler = setInterval(() => { peak = Math.max(peak, rssMb()); }, 50);
    try { await work(); } finally { clearInterval(sampler); }
    return Math.max(peak, rssMb());
}

try {
    for (let attempt = 0; ; attempt++) {
        try { if ((await fetch(baseUrl + "/api/v1/health")).ok) break; } catch {}
        if (attempt > 400) throw new Error("the server didn't start");
        await sleep(25);
    }
    const token = readFileSync(join(dataDirectory, "server-token"), "utf8").trim();
    const headers = { "Authorization": `Bearer ${token}`, "Hiki-Ops-Version": "14", "Content-Type": "application/json", "Origin": baseUrl };
    const workspaceId = (await (await fetch(baseUrl + "/api/v1/workspaces", { headers })).json()).workspaces[0].id;
    const createdAt = new Date().toISOString().replace(/\.\d+Z$/, "Z");

    /** A device: its id and gap-free sequence. */
    function device() {
        const deviceId = crypto.randomUUID();
        let deviceSequence = 1;
        return { deviceId, operation: (changes) => ({ operationId: crypto.randomUUID(), deviceId, deviceSequence: deviceSequence++, createdAt, changes }) };
    }
    async function push(operations) {
        const response = await fetch(baseUrl + "/api/v1/operations", { method: "POST", headers, body: JSON.stringify({ operations }) });
        const body = await response.json();
        if (!response.ok || body.results.some((result) => result.status !== "accepted")) throw new Error("push refused: " + JSON.stringify(body).slice(0, 300));
    }
    async function fullFeed() {
        const response = await fetch(baseUrl + "/api/v1/feed", { headers: { ...headers, "Hiki-Device-Id": crypto.randomUUID() } });
        const text = await response.text();
        if (!response.ok) throw new Error("feed refused: " + text.slice(0, 300));
        return text.length;
    }
    const sockets = [];
    function openSocket() {
        return new Promise((resolve, reject) => {
            const socket = new WebSocket(baseUrl.replace("http", "ws") + "/api/v1/sync", { headers: { Origin: baseUrl } });
            socket.onopen = () => {
                socket.send(JSON.stringify({ token }));
                socket.send(JSON.stringify({ subscribe: { workspaces: [workspaceId] } }));
                sockets.push(socket);
                resolve(socket);
            };
            socket.onerror = (event) => reject(new Error("socket: " + (event.message ?? "error")));
        });
    }
    async function session() {
        await openSocket();
        await fullFeed();
        const simulated = device();
        const pageId = crypto.randomUUID();
        await push([simulated.operation([{ kind: "page.create", pageId, parentId: null, position: "a0", title: "Session page" }])]);
        for (let i = 0; i < 4; i++) {
            await push([simulated.operation([{ kind: "block.create", blockId: crypto.randomUUID(), pageId, position: "a0", text: "A line of a session." }])]);
        }
    }

    await sleep(3000);
    const result = { idleMb: rssMb(), sessions: {} };
    let open = 0;
    for (const count of [1, 10, 50]) {
        const peak = await peakDuring(() => Promise.all(Array.from({ length: count - open }, session)));
        open = count;
        await sleep(2000);
        result.sessions[count] = { peakMb: peak, settledMb: rssMb(), openSockets: sockets.length };
    }

    const large = device();
    const pagesPushed = await peakDuring(async () => {
        for (let batch = 0; batch < 100; batch++) {
            const operations = [];
            for (let i = 0; i < 100; i++) {
                const pageId = crypto.randomUUID();
                operations.push(large.operation([
                    { kind: "page.create", pageId, parentId: null, position: "a0", title: `Page ${batch * 100 + i}` },
                    { kind: "block.create", blockId: crypto.randomUUID(), pageId, position: "a0", text: "First line of a page in a large workspace." },
                    { kind: "block.create", blockId: crypto.randomUUID(), pageId, position: "a1", text: "Second line, a little longer than the first one." },
                ]));
            }
            await push(operations);
        }
    });
    let feedBytes = 0;
    const feedsPeak = await peakDuring(async () => {
        const sizes = await Promise.all(Array.from({ length: 10 }, fullFeed));
        feedBytes = sizes[0];
    });
    const afterFeeds = rssMb();
    await sleep(10_000);
    result.largeWorkspace = {
        pages: 10_000, blocks: 20_000, pushPeakMb: pagesPushed, tenFullFeedsPeakMb: feedsPeak, fullFeedMb: Math.round(feedBytes / 1e5) / 10,
        afterFeedsMb: afterFeeds, settled10sMb: rssMb(),
        workspaceFilesMb: Math.round(directoryBytes(join(dataDirectory, "workspaces")) / 1e5) / 10,
    };
    result.highWaterMarkMb = Math.round(statusKb("VmHWM") / 102.4) / 10;
    for (const socket of sockets) socket.close();
    console.log(JSON.stringify(result, null, 1));
} finally {
    server.kill();
    await sleep(200);
    rmSync(dataDirectory, { recursive: true, force: true });
}

function directoryBytes(directory) {
    return readdirSync(directory).reduce((sum, name) => sum + statSync(join(directory, name)).size, 0);
}
