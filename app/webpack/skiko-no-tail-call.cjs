// Webpack loader for skiko.mjs (applied by app/webpack.config.d/skiko-no-tail-call.js). Skiko's export wrappers end in a
// JS tail call into its Wasm, and Safari 27.2 (macOS and iOS) delivers an f32/f64 argument of 0 or 1 through such a
// call as NaN once the calling Wasm is optimised (WebKit bug 329421, CMP-10986): Compose then measures garbage and the
// app shows a white page. A call inside `try` is never a tail call. Drop this once the Safari versions in use carry the
// WebKit fix (WebKit PR 79391).
// Adapted from White-Wind-LLC/table PR 174 (table-sample/webpack/skiko-no-tail-call.cjs).
'use strict';

// `(...a) => (X = loadedWasm._["X"])(...a)` as skiko ships it, and its minified form `(...e)=>(y=m._.X)(...e)`.
const TAIL_CALL_WRAPPER =
    /\(\.\.\.([\w$]+)\)\s*=>\s*\(\s*([\w$]+)\s*=\s*([\w$]+)\._(\.[\w$]+|\[(["'])[\w$]+\5\])\s*\)\s*\(\s*\.\.\.\1\s*\)/g;

function rewriteTailCallWrappers(source) {
    let count = 0;
    const code = source.replace(TAIL_CALL_WRAPPER, (match, rest, binding, holder, member) => {
        count++;
        const call = `(${binding} = ${holder}._${member})(...${rest})`;
        return `(...${rest}) => { try { return ${call} } catch (e) { throw e } }`;
    });
    return { code, count };
}

function findTailCallWrappers(code) {
    return Array.from(code.matchAll(TAIL_CALL_WRAPPER), (match) => match[0]);
}

function skikoNoTailCallLoader(source) {
    const { code, count } = rewriteTailCallWrappers(source);
    if (count === 0) {
        const file = (this && this.resourcePath) || 'skiko.mjs';
        throw new Error(`${file}: no skiko export wrapper matched, so the Safari 27.2 workaround would not apply`);
    }
    return code;
}

module.exports = skikoNoTailCallLoader;
module.exports.rewriteTailCallWrappers = rewriteTailCallWrappers;
module.exports.findTailCallWrappers = findTailCallWrappers;
