// Makes the web app's spelling files (docs/spellcheck.md "Web"): every file precompressed (`.br`, `.gz`), in a directory
// named after their content, with a manifest of what each transfer costs. Nothing it writes belongs into git.
//
//   node tools/spelling-web/package.mjs --from <directory> --out <directory> [--languages de,en]
//   node tools/spelling-web/package.mjs --engine <nlprule_ffi.wasm> --data <directory> --out <directory> [--languages de,en]
//
// --from is a version of the data as tools/spelling makes it, with its manifest.json. --engine and --data take
// `<code>_tokenizer.bin` and `<code>_rules.bin` straight from the engine's build instead; the languages' names and
// variants then come from Node and the engine. --out becomes the `spelling/` of the web app's
// directory (HIKI_WEB_DIR; a release's web/). Languages whose licence or quality doesn't allow shipping are never taken.
import { createHash } from 'node:crypto';
import { execFile } from 'node:child_process';
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, renameSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { availableParallelism } from 'node:os';
import { join } from 'node:path';
import { promisify, parseArgs } from 'node:util';
import { Engine } from '../../app/web-spelling/engine.js';

const EXCLUDED = new Set(['km', 'ga', 'zh', 'ja', 'ml', 'lt']);
/** The manifest's own format; the web app ignores a manifest with another one (app/web-spelling/client.js). */
const FORMAT = 1;
const run = promisify(execFile);

const { values: options } = parseArgs({
    options: {
        from: { type: 'string' },
        engine: { type: 'string' },
        data: { type: 'string' },
        out: { type: 'string' },
        languages: { type: 'string' },
        jobs: { type: 'string', default: String(Math.max(1, availableParallelism() - 2)) },
    },
});
if (options.from) {
    options.engine = join(options.from, 'engine/web/nlprule_ffi.wasm');
    options.data = join(options.from, 'languages');
}
for (const required of ['engine', 'data', 'out']) {
    if (!options[required]) throw new Error('--' + required + ' is missing');
}

const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');

function displayName(code, inLanguage) {
    const name = new Intl.DisplayNames([inLanguage], { type: 'language', fallback: 'none' }).of(code) ?? new Intl.DisplayNames(['en'], { type: 'language' }).of(code);
    return name.charAt(0).toLocaleUpperCase(inLanguage) + name.slice(1);
}

const nativeManifest = options.from ? JSON.parse(readFileSync(join(options.from, 'manifest.json'), 'utf8')) : { languages: [] };
const described = new Map(nativeManifest.languages.map((language) => [language.code, language]));
const requested = options.languages ? new Set(options.languages.split(',')) : null;
const codes = readdirSync(options.data)
    .flatMap((name) => /^([a-z]{2,3})_rules\.bin$/.exec(name)?.[1] ?? [])
    .filter((code) => !EXCLUDED.has(code) && (!requested || requested.has(code)) && (described.size === 0 || described.has(code)));
if (codes.length === 0) throw new Error('no languages in ' + options.data);
for (const code of requested ?? []) if (!codes.includes(code)) throw new Error('no data for ' + code);

const sources = [{ name: 'engine.wasm', path: options.engine, expected: nativeManifest.engine?.web.sha256 }];
for (const code of codes) {
    for (const part of ['tokenizer', 'rules']) {
        const name = `${code}_${part}.bin`;
        sources.push({ name, path: join(options.data, name), expected: described.get(code)?.[part].sha256 });
    }
}
for (const source of sources) {
    const bytes = readFileSync(source.path);
    source.sha256 = sha256(bytes);
    source.bytes = bytes.length;
    if (source.expected && source.expected !== source.sha256) throw new Error(source.path + ' is not the file of manifest.json');
}
const version = sha256(sources.map((source) => source.name + ' ' + source.sha256).join('\n')).slice(0, 16);

const building = options.out + '.building';
rmSync(building, { recursive: true, force: true });
mkdirSync(join(building, version), { recursive: true });

async function compress(path, target) {
    if (options.from && existsSync(path + '.br')) copyFileSync(path + '.br', target + '.br');
    else await run('brotli', ['-q', '11', '--lgwin=24', '-f', '-o', target + '.br', path]);
    const { stdout } = await run('gzip', ['-9', '-n', '-c', path], { encoding: 'buffer', maxBuffer: 1 << 30 });
    writeFileSync(target + '.gz', stdout);
    return { br: statSync(target + '.br').size, gzip: stdout.length };
}

const queue = sources.slice();
await Promise.all(Array.from({ length: Number(options.jobs) }, async () => {
    for (let source = queue.shift(); source; source = queue.shift()) source.transfer = await compress(source.path, join(building, version, source.name));
}));

const engine = await Engine.compile(readFileSync(options.engine));

function variantsOf(code) {
    const codes = engine.variants(readFileSync(join(options.data, `${code}_rules.bin`)));
    // One variant is no choice.
    return codes.length < 2 ? [] : codes.map((variant) => ({ code: variant, englishName: new Intl.DisplayNames(['en'], { type: 'region' }).of(variant.split('-').pop()) }));
}

const fileEntry = ({ name, sha256, bytes, transfer }) => ({ name, sha256, bytes, transfer });
const byName = new Map(sources.map((source) => [source.name, fileEntry(source)]));
const manifest = {
    format: FORMAT,
    version,
    engine: byName.get('engine.wasm'),
    languages: codes.map((code) => {
        const description = described.get(code) ?? {};
        return {
            code,
            name: description.name ?? displayName(code, code),
            englishName: description.englishName ?? displayName(code, 'en'),
            variants: (description.variants ?? variantsOf(code)).map((variant) => ({ code: variant.code, englishName: variant.englishName })),
            tokenizer: byName.get(`${code}_tokenizer.bin`),
            rules: byName.get(`${code}_rules.bin`),
        };
    }).sort((first, second) => first.englishName.localeCompare(second.englishName, 'en')),
};
const manifestPath = join(building, 'manifest.json');
writeFileSync(manifestPath, JSON.stringify(manifest));
await compress(manifestPath, manifestPath);
rmSync(manifestPath);

rmSync(options.out, { recursive: true, force: true });
renameSync(building, options.out);
const megabytes = (count) => (count / 1e6).toFixed(1) + ' MB';
const total = (encoding) => sources.reduce((sum, source) => sum + source.transfer[encoding], 0);
for (const language of manifest.languages) console.log(`${language.code} ${language.englishName} (${language.name}): ${megabytes(language.tokenizer.transfer.br + language.rules.transfer.br)}`);
console.log(`version ${version}: ${codes.length} languages, engine ${megabytes(manifest.engine.transfer.br)}, br ${megabytes(total('br'))} + gzip ${megabytes(total('gzip'))} = ${megabytes(total('br') + total('gzip'))}`);
