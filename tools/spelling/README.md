# The spelling engine and its data

Hiki checks spelling and grammar with [our fork of nlprule](https://github.com/Tear4Pixelation/nlprule) (docs/spellcheck.md).
Its libraries and the data of 26 languages are too large for git. They live in a directory outside of it, and
[`manifest.json`](manifest.json) here has their version, sizes and SHA-256 sums.

## The directory

`<hiki.spelling.directory>/<version>/`. The Gradle property defaults to `~/Documents/AppDev/nlprule/storage/hiki`, and the
version is the manifest's. So old and new versions exist side by side, and every branch finds its own.

```
manifest.json                                 the same file as here
languages/<code>_tokenizer.bin, .bin.br       the packed data, and the same compressed with Brotli
languages/<code>_rules.bin, .bin.br
engine/web/nlprule_ffi.wasm, .wasm.br         C interface: ffi/src/lib.rs in the fork
engine/linux-x86_64/libhiki_spelling.so       with JNI functions (native/spelling_jni.c)
engine/android/<abi>/libhiki_spelling.so
engine/ios/<Kotlin target>/libnlprule_ffi.a   linked into the framework (native/nlprule.def)
```

Every version Hiki uses is a [release of the fork](https://github.com/Tear4Pixelation/nlprule/releases), without the
uncompressed `.bin` files. `tools/spelling/download.py` puts the one of this manifest in its place. After `build.py
collect` made a new one, publish it before the manifest reaches others:

```bash
tar --exclude='*.bin' -cJf hiki-spelling-<version>.tar.xz <version>
gh release create hiki-spelling-<version> -R Tear4Pixelation/nlprule --target slim hiki-spelling-<version>.tar.xz
```

The web's files need the `.bin` ones too (`brotli -d`).

## manifest.json

```jsonc
{
  "format": 1,
  "version": "0123456789ab",       // changes with every file: part of the key of anything cached
  "source": { "repository": "…", "commit": "…" },   // of the engine
  "engine": {
    "web": { "file": "engine/web/nlprule_ffi.wasm", "bytes": 1, "sha256": "…",
             "brotli": { "file": "engine/web/nlprule_ffi.wasm.br", "bytes": 1, "sha256": "…" } },
    "linux-x86_64": { "file": "…", "bytes": 1, "sha256": "…" }   // and the other platforms, without "brotli"
  },
  "languages": [                   // sorted by englishName
    {
      "code": "pt", "name": "Português", "englishName": "Portuguese",
      // The default first. Empty if there is no choice. The code is what nlprule_load takes.
      "variants": [{ "code": "pt-PT", "englishName": "European" }, { "code": "pt-BR", "englishName": "Brazilian" }],
      "tokenizer": { "file": "languages/pt_tokenizer.bin", "bytes": 1, "sha256": "…", "brotli": { … } },
      "rules": { "file": "languages/pt_rules.bin", "bytes": 1, "sha256": "…", "brotli": { … } }
    }
  ]
}
```

Files are relative to the manifest. Loading a packed file takes seconds, so store the unpacked form. It has to come from
`nlprule_unpack` or `nlprule_store`, which keep all variants, and not from `nlprule_unpacked`.

## Building

Needs Rust, Node, Brotli, a JDK, a C compiler and the Android NDK, and the fork with its compiled languages in
`storage/slim` (its README says how to compile them).

```bash
rustup target add wasm32-unknown-unknown aarch64-linux-android armv7-linux-androideabi x86_64-linux-android \
    aarch64-apple-ios aarch64-apple-ios-sim
tools/spelling/build.py engine linux-x86_64 web android-arm64-v8a android-armeabi-v7a android-x86_64 ios-arm64 ios-simulator-arm64
tools/spelling/build.py collect
```

`collect` also updates `manifest.json` here: commit it. Oniguruma is the regex engine of desktop and Android; the web and
iOS use fancy-regex, which needs no C compiler for them. fancy-regex takes more memory: after 3,000 sentences German needs
about 120 MB and English 90 MB, with Oniguruma 54 MB and 40 MB (2026-12-25, measured on Linux).

## In the apps

`:app:collect…Spelling…` checks the sums and copies what a platform needs (app/build.gradle.kts). Without the directory
the apps build as well, and `createSpellEngine()` returns null. `-Phiki.spelling.required=true` makes that an error; use it
for releases. A file which is missing or changed is always an error.

The apps ship the `.br` files. `LocalSpellEngine` unpacks a language when it is first used and keeps the result in the
cache directory: `~/.cache/hiki/spelling/<version>` on desktop, the app's cache directory on Android and iOS.
