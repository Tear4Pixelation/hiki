import { SpellingClient } from '/web-spelling/client.js';

const element = (id) => document.getElementById(id);
const megabytes = (bytes) => (bytes / 1e6).toFixed(1) + ' MB';
const measurements = [];
let selected = 'de';
// In another language every word would count as misspelled and need suggestions, which takes several times as long.
const samples = { de: 'Ich sehe den Frau.', en: 'She have a dog.' };

function log(line) {
    measurements.push(line);
    element('log').textContent = measurements.join('\n');
}

async function timed(label, action) {
    const start = performance.now();
    const result = await action();
    const milliseconds = performance.now() - start;
    log(`${label}: ${milliseconds.toFixed(0)} ms, engine memory ${megabytes(await client.memoryBytes())}`);
    return { result, milliseconds };
}

const client = new SpellingClient(showLanguages);

function describe({ state, bytes, fraction }) {
    if (state === 'downloading') return `${Math.round(fraction * 100)} %`;
    return state === 'ready' ? 'ready' : `${state === 'failed' ? 'failed, ' : ''}download ${megabytes(bytes)}`;
}

function showLanguages() {
    element('languages').replaceChildren(...client.languages.flatMap(({ code, name }) => {
        const button = document.createElement('button');
        button.textContent = `${name}: ${describe(client.states[code])}`;
        button.setAttribute('aria-pressed', String(code === selected));
        button.addEventListener('click', async () => {
            if (samples[code] && Object.values(samples).includes(element('text').value)) element('text').value = samples[code];
            selected = code;
            showLanguages();
            if (client.states[code].state !== 'ready') await timed(`download ${code}`, () => client.download(code));
        });
        if (client.states[code].state !== 'ready') return [button];
        const remove = document.createElement('button');
        remove.textContent = `Delete ${name}`;
        remove.addEventListener('click', () => client.remove(code));
        return [button, remove];
    }));
}

element('check').addEventListener('click', async () => {
    const text = element('text').value;
    const { result } = await timed(`check ${selected}`, () => client.check(text, selected));
    element('result').textContent = JSON.parse(result)
        .map((match) => `${text.slice(match.start, match.end)} → ${match.replacements.slice(0, 5).join(', ')}\n  ${match.message} (${match.rule})`).join('\n') || 'nothing found';
});
element('many').addEventListener('click', () => timed(`200 sentences ${selected}`, async () => {
    for (let i = 0; i < 200; i++) await client.check(`${element('text').value} ${i}`, selected);
}));
element('both').addEventListener('click', async () => {
    for (const code of ['de', 'en']) {
        if (client.states[code]?.state !== 'ready') await timed(`download ${code}`, () => client.download(code));
        await timed(`check ${code}`, () => client.check('Text', code));
    }
});
element('release').addEventListener('click', () => {
    client.release();
    log('released');
});

const start = performance.now();
await client.started;
log(`languages known after ${(performance.now() - start).toFixed(0)} ms: ` +
    `${client.languages.filter(({ code }) => client.states[code].state === 'ready').map(({ code }) => code).join(', ') || 'none'} stored`);
const estimate = await navigator.storage?.estimate?.();
element('environment').textContent = `Secure page: ${isSecureContext ? 'yes' : 'NO (nothing can be stored)'}. ` +
    (estimate ? `Storage: ${megabytes(estimate.usage)} used of ${megabytes(estimate.quota)}.` : '');
let offline = 'offline: not available';
try {
    await navigator.serviceWorker.register('/offline.js');
    await navigator.serviceWorker.ready;
    offline = 'offline: ready';
} catch (failure) {
    offline += ` (${failure.message ?? failure})`;
}
log(offline);
// For browser_test.py.
window.spelling = client;
document.documentElement.dataset.ready = '';
