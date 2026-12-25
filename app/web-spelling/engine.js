// The nlprule engine as WebAssembly (its C interface: ffi/src/lib.rs of our fork), and the languages loaded into it.
import { isSameVersion } from './store.js';

/** The mistakes of a text are found by one compiled engine; its memory only ever grows, until the worker ends. */
export class Engine {
    constructor(instance) {
        this.library = instance.exports;
        this.today = '';
    }

    static async compile(bytes) {
        return new Engine(await WebAssembly.instantiate(await WebAssembly.compile(bytes), {}));
    }

    get memoryBytes() {
        return this.library.memory.buffer.byteLength;
    }

    /** Loads a language for [variant] ("de", "en-GB") and returns its pointer, or 0 if the files are not valid. */
    load(tokenizer, rules, variant) {
        this.setToday();
        return this.passing([tokenizer, rules, encode(variant)], (...parts) => this.library.nlprule_load(...parts));
    }

    unload(checker) {
        this.library.nlprule_unload(checker);
    }

    /** The engine's JSON array of matches in [text], with UTF-16 offsets. */
    check(checker, text) {
        this.setToday();
        const buffer = this.passing([encode(text)], (pointer, length) => this.library.nlprule_check(checker, pointer, length));
        return buffer === 0 ? '[]' : new TextDecoder().decode(this.take(buffer));
    }

    /** A tokenizer's (part 0) or rules' (1) file in the form that loads fast, with all variants of the language. */
    unpack(file, part) {
        const buffer = this.passing([file], (pointer, length) => this.library.nlprule_unpack(pointer, length, part));
        if (buffer === 0) throw new Error('the engine can not read the language');
        return this.take(buffer);
    }

    /** The codes of the variants in a file of rules, the default one first (for tools/spelling-web/package.mjs). */
    variants(rules) {
        return JSON.parse(new TextDecoder().decode(this.take(this.passing([rules], (pointer, length) => this.library.nlprule_variants(pointer, length)))));
    }

    /** The language of [text] out of [candidates], or null if it is unclear. */
    detect(text, candidates) {
        const buffer = this.passing([encode(text), encode(candidates.join(','))], (...parts) => this.library.nlprule_detect(...parts));
        return buffer === 0 ? null : new TextDecoder().decode(this.take(buffer)) || null;
    }

    /** Some rules check dates, and WebAssembly has no clock. */
    setToday() {
        const now = new Date();
        const today = now.toDateString();
        if (today === this.today) return;
        this.library.nlprule_set_today(now.getFullYear(), now.getMonth() + 1, now.getDate());
        this.today = today;
    }

    passing(parts, call) {
        const passed = parts.map((bytes) => {
            const pointer = this.library.nlprule_allocate(bytes.length);
            new Uint8Array(this.library.memory.buffer, pointer, bytes.length).set(bytes);
            return [pointer, bytes.length];
        });
        const result = call(...passed.flat());
        for (const [pointer, length] of passed) this.library.nlprule_free(pointer, length);
        return result >>> 0;
    }

    take(buffer) {
        const [pointer, length] = new Uint32Array(this.library.memory.buffer, buffer, 2);
        const bytes = new Uint8Array(this.library.memory.buffer, pointer, length).slice();
        this.library.nlprule_buffer_free(buffer);
        return bytes;
    }
}

function encode(text) {
    return new TextEncoder().encode(text);
}

/** At most this many languages (or variants) are loaded; the least recently used one makes room. */
export const MAXIMUM_LOADED = 2;
/**
 * Two languages need 90 to 110 MB. Dropped ones leave gaps, so after some changes of language the memory is above that:
 * then the page starts a new worker.
 */
const BLOATED_BYTES = 115e6;

/**
 * The loaded languages. [store]: a SpellingStore. The engine is instantiated once per version: a language which is still
 * on older data after an update brings its own.
 */
export class LoadedLanguages {
    constructor(store, compile = Engine.compile) {
        this.store = store;
        this.compile = compile;
        this.engines = new Map(); // sha256 of the wasm → Engine
        this.loaded = new Map(); // variant → { engineHash, checker }, least recently used first
    }

    get memoryBytes() {
        return Array.from(this.engines.values()).reduce((sum, engine) => sum + engine.memoryBytes, 0);
    }

    /**
     * Checks [text] as [variant] of the stored language [code]: `{ issues }` (JSON text), or `{ missing: true }` if it
     * isn't stored (any more). `isBloated`: this worker should be replaced to give memory back.
     */
    async check(text, code, variant) {
        let isBloated = false;
        if (!this.loaded.has(variant)) {
            const makesRoom = this.loaded.size >= MAXIMUM_LOADED;
            if (!(await this.load(code, variant))) return { missing: true };
            isBloated = makesRoom && this.memoryBytes > BLOATED_BYTES;
        }
        const language = this.loaded.get(variant);
        this.loaded.delete(variant);
        this.loaded.set(variant, language);
        return { issues: this.guarded(language.engineHash, (engine) => engine.check(language.checker, text)), isBloated };
    }

    async detect(text, candidates) {
        let engineHash = this.engines.keys().next().value;
        if (engineHash === undefined) {
            const keys = await this.store.keys();
            const record = (await this.store.records()).find((candidate) => this.store.isUsable(candidate, keys));
            if (!record) return null;
            engineHash = record.engine.sha256;
            await this.engine(record);
        }
        return this.guarded(engineHash, (engine) => engine.detect(text, candidates));
    }

    async engine(record) {
        const engineHash = record.engine.sha256;
        if (!this.engines.has(engineHash)) {
            const bytes = await this.store.readFile(record.engine);
            if (!bytes) return null;
            this.engines.set(engineHash, await this.compile(bytes));
        }
        return this.engines.get(engineHash);
    }

    /** False if the language isn't stored. */
    async load(code, variant) {
        const record = await this.store.record(code);
        if (!record) return false;
        const isEngineThere = await this.engine(record);
        const parts = isEngineThere && ((await this.store.readUnpacked(record)) ?? (await this.store.readPacked(record)));
        if (!parts) {
            // An update deletes the old files once it is stored, maybe between two reads: then the new version is there.
            const now = await this.store.record(code);
            return now !== null && !isSameVersion(now, record) && this.load(code, variant);
        }
        while (this.loaded.size >= MAXIMUM_LOADED) this.unloadOldest();
        const engineHash = record.engine.sha256;
        // Unloading may have dropped an engine nothing used any more.
        await this.engine(record);
        let checker;
        try {
            checker = this.guarded(engineHash, (engine) => engine.load(parts.tokenizer, parts.rules, variant));
            if (checker === 0) throw new Error('the stored files of ' + variant + ' could not be loaded');
        } catch (failure) {
            // Without the damaged files: from the packed form, or missing. Intact ones: no memory, or a bug.
            if (await this.store.deleteIfDamaged(record)) return this.load(code, variant);
            throw failure;
        }
        this.loaded.set(variant, { engineHash, checker });
        return true;
    }

    unloadOldest() {
        const [variant, { engineHash, checker }] = this.loaded.entries().next().value;
        this.loaded.delete(variant);
        this.guarded(engineHash, (engine) => engine.unload(checker));
        if (!Array.from(this.loaded.values()).some((language) => language.engineHash === engineHash)) this.engines.delete(engineHash);
    }

    /** After a trap (a bug in a rule, no memory left) an instance's memory can't be trusted: it goes with its languages. */
    guarded(engineHash, call) {
        try {
            return call(this.engines.get(engineHash));
        } catch (failure) {
            this.engines.delete(engineHash);
            for (const [variant, language] of Array.from(this.loaded)) {
                if (language.engineHash === engineHash) this.loaded.delete(variant);
            }
            throw failure;
        }
    }
}
