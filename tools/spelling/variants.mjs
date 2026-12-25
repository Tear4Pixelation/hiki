// Prints the variants of files of rules as JSON: {"pt_rules.bin": ["pt-PT", "pt-BR"], ...}.
// Usage: node variants.mjs <nlprule_ffi.wasm> <rules.bin>...
import { readFileSync } from "node:fs";
import { basename } from "node:path";

const [wasmPath, ...rulesPaths] = process.argv.slice(2);
const { instance } = await WebAssembly.instantiate(readFileSync(wasmPath), {});
const library = instance.exports;

const variants = {};
for (const path of rulesPaths) {
  const rules = readFileSync(path);
  const pointer = library.nlprule_allocate(rules.length);
  new Uint8Array(library.memory.buffer, pointer, rules.length).set(rules);
  const buffer = library.nlprule_variants(pointer, rules.length);
  library.nlprule_free(pointer, rules.length);
  if (buffer === 0) throw new Error(`${path} is not valid`);
  const [data, length] = new Uint32Array(library.memory.buffer, buffer, 2);
  variants[basename(path)] = JSON.parse(new TextDecoder().decode(new Uint8Array(library.memory.buffer, data, length)));
  library.nlprule_buffer_free(buffer);
}
console.log(JSON.stringify(variants));
