// TEMPORARY: load generator for the server RAM measurements (scripts/measure.sh). Node >= 22 (global fetch + WebSocket).
// Usage: node load-test.mjs <baseUrl> <token> [postCount] [webSocketClients] [concurrency]
// 1. Connects N WebSocket clients to /api/v1/sync (first-message auth) and counts notifications.
// 2. Each of `concurrency` devices creates a page and 32 blocks, then POSTs block.editText operations (~1 KB text,
//    one operation per request, in device order) until postCount operations are pushed in total. Every edit is
//    validated and applied to the materialized tables by the server.
// 3. Every WebSocket client pages all operations back (limit 1000) concurrently.

const baseUrl = process.argv[2] ?? "http://127.0.0.1:18790";
const token = process.argv[3];
const postCount = Number(process.argv[4] ?? 20000);
const webSocketClientCount = Number(process.argv[5] ?? 10);
const concurrency = Number(process.argv[6] ?? 16);
const payloadText = "x".repeat(900);
const blocksPerDevice = 32;
const headers = { "Content-Type": "application/json", "Authorization": `Bearer ${token}`, "Hiki-Ops-Version": "1" };
const createdAt = new Date().toISOString().replace(/\.\d+Z$/, "Z");

const notificationCounts = new Array(webSocketClientCount).fill(0);
const sockets = await Promise.all(
    Array.from({ length: webSocketClientCount }, (_, clientIndex) => new Promise((resolve, reject) => {
        const socket = new WebSocket(baseUrl.replace("http", "ws") + "/api/v1/sync");
        socket.onmessage = () => { notificationCounts[clientIndex]++; };
        socket.onopen = () => { socket.send(JSON.stringify({ token })); resolve(socket); };
        socket.onerror = (event) => reject(new Error("WebSocket error " + event.message));
    })),
);

let pushed = 0;
let failedPosts = 0;
async function post(operations) {
    const response = await fetch(baseUrl + "/api/v1/operations", { method: "POST", headers, body: JSON.stringify({ operations }) });
    const body = await response.json();
    if (!response.ok || body.results.some((result) => result.status !== "accepted")) failedPosts++;
}

async function deviceWorker() {
    const deviceId = crypto.randomUUID();
    let deviceSequence = 1;
    const operation = (changes) => ({ operationId: crypto.randomUUID(), deviceId, deviceSequence: deviceSequence++, createdAt, changes });
    const pageId = crypto.randomUUID();
    const blockIds = Array.from({ length: blocksPerDevice }, () => crypto.randomUUID());
    await post([operation([
        { kind: "page.create", pageId, parentId: null, position: "a0", title: "Load" },
        ...blockIds.map((blockId) => ({ kind: "block.create", blockId, pageId, position: "a0", text: "" })),
    ])]);
    pushed++;
    let edit = 0;
    while (pushed < postCount) {
        pushed++;
        // Same device, base 0: never a conflict copy (the device wrote the current text itself).
        await post([operation([{ kind: "block.editText", blockId: blockIds[edit++ % blocksPerDevice], text: payloadText, baseTextVersion: 0 }])]);
    }
}
const postStart = performance.now();
await Promise.all(Array.from({ length: concurrency }, deviceWorker));
const postSeconds = (performance.now() - postStart) / 1000;

async function pageAll() {
    let after = 0;
    let received = 0;
    let bytes = 0;
    for (;;) {
        const response = await fetch(`${baseUrl}/api/v1/operations?after=${after}&limit=1000`, { headers });
        const text = await response.text();
        bytes += text.length;
        const page = JSON.parse(text);
        received += page.operations.length;
        if (page.operations.length > 0) after = page.operations[page.operations.length - 1].serverSequence;
        if (!page.hasMore) return { received, bytes };
    }
}
const pullStart = performance.now();
const pullResults = await Promise.all(Array.from({ length: webSocketClientCount }, pageAll));
const pullSeconds = (performance.now() - pullStart) / 1000;

await new Promise((resolve) => setTimeout(resolve, 500));
sockets.forEach((socket) => socket.close());
const totalPulledBytes = pullResults.reduce((sum, result) => sum + result.bytes, 0);
console.log(JSON.stringify({
    posts: pushed,
    failedPosts,
    postSeconds: Number(postSeconds.toFixed(2)),
    postsPerSecond: Math.round(pushed / postSeconds),
    pullClients: webSocketClientCount,
    operationsPerClient: pullResults.map((result) => result.received)[0],
    pullSeconds: Number(pullSeconds.toFixed(2)),
    pullMegabytesPerSecond: Number((totalPulledBytes / 1e6 / pullSeconds).toFixed(1)),
    notificationsPerClient: { min: Math.min(...notificationCounts), max: Math.max(...notificationCounts) },
}));
process.exit(0);
