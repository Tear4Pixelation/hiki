// The spelling worker, in one of two roles (client.js): the long-lived one checks texts, a short-lived one downloads
// a language. Requests are `{ id, command, ... }`, handled one after another; replies `{ id, result }` or
// `{ id, error, outdated }`. Texts are never logged.
import { LoadedLanguages } from './engine.js';
import { OutdatedManifestError, install } from './install.js';
import { SpellingStore } from './store.js';

const PROGRESS_INTERVAL_MILLIS = 100;
const store = new SpellingStore();
const languages = new LoadedLanguages(store);

const commands = {
    check: ({ text, code, variant }) => languages.check(text, code, variant),
    detect: ({ text, candidates }) => languages.detect(text, candidates),
    memory: () => languages.memoryBytes,
    install: ({ id, manifest, encoding, code }) => {
        let lastSent = 0;
        const onProgress = (fraction) => {
            const now = Date.now();
            if (now - lastSent < PROGRESS_INTERVAL_MILLIS && fraction < 1) return;
            lastSent = now;
            postMessage({ id, progress: fraction });
        };
        return install({ store, manifest, encoding, code, onProgress });
    },
};

let previousRequest = Promise.resolve();
self.addEventListener('message', ({ data: request }) => {
    previousRequest = previousRequest.then(async () => {
        try {
            postMessage({ id: request.id, result: await commands[request.command](request) });
        } catch (failure) {
            postMessage({ id: request.id, error: String(failure), outdated: failure instanceof OutdatedManifestError });
        }
    });
});
