// node tools/web-perf/feed_rows_test.mjs [fixture]: checks storage/web-worker/feed-rows.js (the SQLite worker's feed
// row mapping, docs/web-load-perf.md P1) against the cases FeedStagingSpecTest writes to storage/build/feed-rows-fixture.json
// (run `:storage:jvmTest --tests io.hiki.storage.FeedStagingSpecTest` first). Also checks the multi-row statements and
// the line splitter.
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import { LineSplitter, StagedRows, rowArguments } from '../../storage/web-worker/feed-rows.js';

const here = dirname(fileURLToPath(import.meta.url));
const fixturePath = process.argv[2] || join(here, '../../storage/build/feed-rows-fixture.json');
const fixture = JSON.parse(readFileSync(fixturePath, 'utf8'));
const spec = { clear: fixture.spec.clear, kinds: fixture.spec.kinds };
let failures = 0;

function check(name, actual, expected) {
    const same = JSON.stringify(actual) === JSON.stringify(expected);
    if (!same) failures++;
    console.log((same ? 'PASS ' : 'FAIL ') + name + (same ? '' : ' -> ' + JSON.stringify(actual) + ' expected ' + JSON.stringify(expected)));
}

for (const testCase of fixture.cases) {
    check(testCase.line.slice(0, 70), rowArguments(spec, JSON.parse(testCase.line)), testCase.expected);
}

// Multi-row statements: 250 blocks of 10 columns -> statements of 99 rows (990 parameters), the last one shorter.
const staged = new StagedRows(spec);
for (let i = 0; i < 250; i++) staged.add('block', ['b' + i, 'p', 'a0', 't', 0, null, 0, null, null, null]);
const statements = [];
staged.flush((sql, bindings) => statements.push([sql.split('(?').length - 1, bindings.length]));
check('block statements', statements, [[99, 990], [99, 990], [52, 520]]);
check('flushed', staged.pending, 0);

const splitter = new LineSplitter();
const lines = [...splitter.push('{"a":1}\n{"b"'), ...splitter.push(':2}\n\n{"c":3}')];
check('split lines', [...lines, splitter.finish()], ['{"a":1}', '{"b":2}', '', '{"c":3}']);

console.log('FAILURES ' + failures);
process.exit(failures === 0 ? 0 : 1);
