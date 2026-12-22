// A workspace's first feed, parsed and staged in the database worker (docs/web-load-perf.md P1). The spec comes from
// Kotlin (FeedStagingSpec.toJson): which row kinds this worker stages and how a row's JSON fields become the staging
// table's columns. `rowArguments` is the twin of FeedStagingSpec.arguments (FeedStagingSpecTest checks the Kotlin one
// against RowSql; tools/web-perf/feed_rows_test.mjs checks this one against the same cases). Anything it can't map
// exactly returns null: the line goes back to Kotlin unchanged.

const MAX_PARAMETERS = 999;

/** [kindField, argument array] for a parsed feed line, or null (not a staged kind, or a value the rules can't map). */
export function rowArguments(spec, line) {
    if (line === null || typeof line !== 'object' || Array.isArray(line)) return null;
    let kindField = null;
    for (const key of Object.keys(line)) {
        if (line[key] === null) continue;
        if (kindField !== null) return null;
        kindField = key;
    }
    const kind = kindField === null ? undefined : spec.kinds[kindField];
    if (!kind) return null;
    const row = line[kindField];
    if (row === null || typeof row !== 'object' || Array.isArray(row)) return null;
    const values = [];
    for (const [field, rule] of kind.columns) {
        const value = columnValue(row[field], rule);
        if (value === undefined) return null;
        values.push(value);
    }
    return [kindField, values];
}

/** The column value for one JSON field under [rule], or undefined when it can't be mapped exactly. */
function columnValue(value, rule) {
    const absent = value === undefined || value === null;
    switch (rule) {
        case 'text':
            return typeof value === 'string' ? value : undefined;
        case 'textOrNull':
            return absent ? null : (typeof value === 'string' ? value : undefined);
        case 'bool':
            return absent ? 0 : (typeof value === 'boolean' ? (value ? 1 : 0) : undefined);
        case 'int':
            return absent ? 0 : (Number.isSafeInteger(value) ? value : undefined);
        case 'intOrNull':
            return absent ? null : (Number.isSafeInteger(value) ? value : undefined);
        case 'nullOnly':
            return absent ? null : undefined;
        case 'canvasLayout':
            if (absent || value === 'document') return null;
            return value === 'canvas' ? 'canvas' : undefined;
        default:
            return undefined;
    }
}

/**
 * Collects staged rows per kind and writes them as multi-row INSERTs (at most MAX_PARAMETERS parameters each), the
 * same statements Kotlin's insertRows builds. [execute] runs one statement with its bindings.
 */
export class StagedRows {
    constructor(spec) {
        this.spec = spec;
        this.rows = new Map();
        this.count = 0;
    }

    add(kindField, values) {
        let list = this.rows.get(kindField);
        if (!list) {
            list = [];
            this.rows.set(kindField, list);
        }
        list.push(values);
        this.count++;
    }

    get pending() {
        let total = 0;
        for (const list of this.rows.values()) total += list.length;
        return total;
    }

    /** Writes every collected row with [execute](sql, bindings) and forgets them. */
    flush(execute) {
        for (const [kindField, list] of this.rows) {
            const insertSql = this.spec.kinds[kindField].insert;
            const valuesAt = insertSql.lastIndexOf('VALUES');
            const prefix = insertSql.substring(0, valuesAt) + 'VALUES ';
            const columns = this.spec.kinds[kindField].columns.length;
            const group = '(' + new Array(columns).fill('?').join(', ') + ')';
            const perStatement = Math.max(1, Math.floor(MAX_PARAMETERS / columns));
            for (let start = 0; start < list.length; start += perStatement) {
                const chunk = list.slice(start, start + perStatement);
                const sql = chunk.length === 1 ? insertSql : prefix + new Array(chunk.length).fill(group).join(', ');
                execute(sql, chunk.flat());
            }
        }
        this.rows.clear();
    }
}

/**
 * Splits a stream of text chunks into lines: [push] each decoded chunk, get the complete lines back; [finish] returns
 * the last line (if the stream didn't end with a newline).
 */
export class LineSplitter {
    constructor() {
        this.rest = '';
    }

    push(text) {
        const joined = this.rest + text;
        const lines = joined.split('\n');
        this.rest = lines.pop();
        return lines;
    }

    finish() {
        const last = this.rest;
        this.rest = '';
        return last;
    }
}
