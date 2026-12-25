# Spellchecking in the editor: research and proposal

Status: **built** (2026-12-25), not released: our own engine, [Tear4Pixelation/nlprule](https://github.com/Tear4Pixelation/nlprule),
on every platform. The UI is specified in [ui-spelling.md](ui-spelling.md); the engine and its data are made with
`tools/spelling` and `tools/spelling-web`. This document is the research that led there, and "Web" describes the web part.

> **Decided 2026-12-25:** 26 languages (49 MB of data together; Belarusian and Persian
> are left out, because their dictionaries' licences are unclear). The apps ship all of them; the web asks before each
> download. Not offered: Khmer (its licence is non-commercial), Irish (licence unclear), Chinese, Japanese, Malayalam
> and Lithuanian (too few rules). The phases below (Enchant, Android's service, Hunspell) are history.
>
> **Finding new languages:** `detect` never returns Asturian, Breton, Crimean Tatar and Galician, and with them as
> candidates it doesn't return French, Spanish, Italian, Portuguese, Catalan, Tagalog, Russian, Ukrainian, Belarusian
> and Serbian either. So they are left out unless the user writes in them, and `OTHER_LANGUAGE` keeps it strict. Measured with up to 600
> Tatoeba sentences of 25 to 60 characters per language: 0 to 0.5 % wrong, German 75 %, French 54 % and Spanish 26 % found; with
> more than 60 characters 97, 94 and 68 %.

> **Update 2026-12-24:** our fork does spelling *and* grammar for about 30 languages, without a server, in the browser
> as well. It can replace the separate engines per platform (Enchant, Android's service, Hunspell in wasm) which the
> rest of this document proposes. Where both differ, "Our fork" in §2 is the newer recommendation.

## Summary

- **No platform gives Hiki squiggles for free today, and none can.** Compose draws every glyph itself: on desktop
  and Android in Skia/Android canvas, on the web in a `<canvas>`. The browser's own spellcheck works only on real DOM
  text, and Compose's Android text field draws no spell-check underlines. The only thing that works today is the
  **Android soft keyboard's** autocorrect and suggestion strip, which Hiki already switches on (Settings → Editing →
  Spelling, never in code). Desktop and web say "Not available on this device yet".
- **So the squiggles, the menu and the "Add to dictionary" are Hiki's own UI on every platform.** Only the
  *engine* that says "this word is wrong, try these" differs per platform. Hiki already has the hard part of the
  drawing: the find bar's highlights map raw-text ranges to the laid-out text, in the active block *and* in the
  rendered inactive blocks. Squiggles can use the same path.
- **Engines.** German needs real Hunspell-style affix and compound rules (word lists like SymSpell fail on German
  compounds). The recommended engines all speak Hunspell dictionaries, all offline:
  - Linux desktop: **Enchant** (system library, LGPL) through JNA, using the system's Hunspell/Nuspell dictionaries.
  - Android: the **system spell checker service** (`SpellCheckerSession`), the same one the keyboard uses.
  - Web (iPad): a **Hunspell-compatible engine compiled to wasm** (spellbook or Hunspell via Emscripten) in a Web
    Worker, with dictionaries **served by the user's own Hiki server** (same origin, never a third-party CDN).
  - Windows/macOS desktop, if they ever ship: `ISpellChecker` / `NSSpellChecker`.
- **Grammar is a separate, opt-in phase.** LanguageTool is excellent for German and English, LGPL, but Java and
  heavy (the one on this machine, started by the Eloquent Flatpak, uses **514–585 MB RSS**; their guidance is ~1 GB
  heap per language). It cannot run in the browser or on a phone, and **not on the Hiki server** (user decision
  2026-12-24: the server stays light). So: a client URL setting for a LanguageTool the user runs themselves (desktop),
  and, as the middle ground for every platform, **our nlprule fork** (LanguageTool's rules and spelling in Rust, no
  JVM, about 30 languages, runs as wasm; §2 "Our fork").
- **Web download:** with our fork +1.2 MB for the engine and 0.3–6.5 MB per language (German 4.4 MB); spelling with
  Hunspell alone would add roughly **+0.7–1 MB** (Brotli) to the ~6.5 MB the web app transfers today, loaded
  only when spellcheck is on, after the editor is up, and cached (§2 "Web download size").

### Recommendation

| Phase | What | Effort (agent days, rough) |
|---|---|---|
| **S0** | Common seam + UI: `SpellChecker` interface, tokenizer that skips code/math/URLs/mentions/chips/formulas, squiggles in active and inactive blocks, suggestions group in the editor's context menu, Add to dictionary / Ignore, Settings (languages, personal dictionary). A trivial fake engine for tests. | M (3–5) |
| **S1** | Engines for the two native targets: Enchant on Linux (JNA), `SpellCheckerSession` on Android. | M (2–4) |
| **S2** | Web: Hunspell-compatible wasm engine in a Worker; Hiki server serves `de`/`en` dictionaries as static, cacheable files. Measure load time and RAM on the iPad before deciding between spellbook and Hunspell-wasm. | M–L (4–7) |
| **S3** | Personal dictionary synced per account (with the planned `/api/v1/me/preferences`, or its own small endpoint). | S (1–2) |
| **G1** | Spelling and grammar with **our nlprule fork** on every platform, instead of S1 and S2: native library for desktop, Android and iOS, wasm in a Worker for the web, data per language from the Hiki server. Measure memory on the iPad first. Optionally a client URL setting for a self-run LanguageTool (desktop, default off). Nothing runs on the Hiki server. | M–L (4–7) |

Build S0 first, then try G1 on the iPad. If its memory is fine there, S1 and S2 are not needed: one engine gives the
same results everywhere. If not, S2 stays the fallback for the web. S0 is needed in both cases.

---

## 1. Where text is edited today, and what each platform gives for free

### The editor's text input (all targets, `commonMain`)

- **One `BasicTextField`, for the active block only.** `PageEditor.kt` composes the field inside `ActiveBlock`; its
  state is the editor's shared `TextFieldState` `editor.blockField` (docs/editor.md §8). Every other block is drawn
  by `InactiveBlock` (`PageEditor.kt:2722`) as styled text (`DisplayProjection` + `ChippedText`), not as a field.
  Squiggles therefore have to be drawn in **two** places: the field and the inactive renderer.
- **The field shows a transformed text.** It has an `outputTransformation` (inline formulas become one-space chip
  placeholders, inline math is rendered over the field, links and dates as chips). Raw offsets and layout offsets
  differ. The find bar already solves exactly this: `drawFindHighlights(layout, findLayoutRanges(…) { raw ->
  entry.layoutOffsetOf(raw, layout) })` in the field (`PageEditor.kt:2611`) and `chipped.map.toOutput(display
  .rawToDisplay(raw))` for inactive blocks (`PageEditor.kt:2762`, drawn at `:2868`). Spell results should be kept as
  **raw-text ranges** and mapped the same way.
- **Existing setting.** `EditorSettings.spellCheck` (`settings/EditorPreferences.kt:32`, per device) feeds
  `KeyboardOptions(autoCorrectEnabled = editor.settings.spellCheck && !kind.isFenced)` (`PageEditor.kt:2629`).
  Settings → Editing → "Spelling" (`settings/DevicePages.kt:262`) enables it only where `supportsAutocorrect()` is
  true: Android `true`, JVM and wasm `false` (`SettingsPlatform.*.kt`).
- **Context menu.** The editor has its own menu (`editor/EditorContextMenu.kt`: Edit / Format / Block / Delete
  groups), opened by right-click, long press, or the keyboard. Other fields use `TextFieldContextMenu.kt`; on desktop
  Compose's own menus are drawn by `HikiDesktopContextMenuRepresentation`. A "Suggestions" group goes at the top of
  the editor's menu.
- Other text inputs (title `PageTitleField.kt`, table cells `TableBlock.kt`, comments `CommentField.kt`, property
  values) are separate fields. The title and comments are worth checking in a later step; code fields
  (`CodeBlockFrame.kt`, `HikiCodeField.kt`) already turn autocorrect off and must never be checked.

### Per platform

| Target | Free spellcheck? | Lost by our editor? |
|---|---|---|
| **Android** | The keyboard (Gboard, Samsung, AOSP) autocorrects and offers suggestions in its strip; Hiki enables this. | The red underline that an Android `EditText` draws (from `SuggestionSpan`s) is **not drawn by Compose's `BasicTextField`**, old or new, and there is no API to get those spans. Developers building spell-checking Compose fields report the same wall ([Kotlin Slack](https://slack-chats.kotlinlang.org/t/26771103/is-there-a-spellchecker-for-compose-text-input-field-thats-s), [ComposeTextEditorLibrary](https://klibs.io/project/Wavesonics/ComposeTextEditorLibrary)). The system checker itself is still usable directly (§2). |
| **Desktop JVM (Linux)** | Nothing: Compose Desktop has no spellcheck, and AWT input methods do not provide it. | Nothing to lose. |
| **Web (wasm, iPad)** | Browsers spellcheck real DOM editables only. Compose renders to `<canvas>` and types into a hidden, transparent `contenteditable` per session (docs/ime-web-research.md, "How Compose web text input works"). Chrome's own docs: built-in spellcheck "only works in non-`<canvas>` elements" ([EditContext blog](https://developer.chrome.com/blog/introducing-editcontext-api)). There is **no JavaScript API to ask the browser's spellchecker** about a word. | Squiggles: yes, lost (they would land on the invisible element, if at all). The iPad keyboard's predictions bar may still work on the hidden element; whether iOS autocorrect replaces text there is **unverified** (open question 7). EditContext would not change this: Compose still draws in a canvas. |
| **iOS native** | No iOS target in the build. | — |

## 2. Options, compared

### Engines

| Option | Platforms | Accuracy (de/en) | Offline / privacy | Licence (AGPL-3.0+ OK?) | Size / RAM | Effort |
|---|---|---|---|---|---|---|
| **Enchant** ([rrthomas/enchant](https://github.com/rrthomas/enchant)): one C API over Hunspell, Nuspell, Aspell, Hspell, Voikko, AppleSpell | Linux desktop (also mac/Windows builds exist, but not standard there) | Hunspell/Nuspell quality: good for both; German compounds handled by igerman98's rules | Fully local | LGPL-2.1+, system library loaded at runtime: **yes** | No bundle; uses installed `hunspell-de`, `hunspell-en_*` (Arch: `hunspell-de`, `hunspell-en_us`). A Hunspell dictionary is roughly tens of MB in RAM (measure). | S–M: JNA bindings for ~6 functions (`enchant_broker_init`, `request_dict`, `dict_check`, `dict_suggest`, `dict_add`, `free_string_list`). Java 21 (our toolchain) has FFM only as preview, so JNA ([Apache-2.0/LGPL](https://github.com/java-native-access/jna)). |
| **Hunspell via JNI/JNA directly** ([hunspell](https://github.com/hunspell/hunspell)) | Desktop | Same | Local | MPL-1.1/GPL-2.0+/LGPL-2.1+ tri-licence: **yes** | Same; bundling the native lib per OS adds work | M; Enchant is the easier Linux path |
| **Android `SpellCheckerSession`** ([docs](https://developer.android.com/reference/android/view/textservice/SpellCheckerSession), `TextServicesManager`) | Android | Whatever the user's system checker is (Gboard/AOSP/Samsung); knows the user's keyboard dictionary | On-device for the common checkers | Platform API: **yes** | None in the app | S–M: async API (`getSentenceSuggestions`), map results to raw ranges; respects the system language list |
| **`NSSpellChecker`** ([docs](https://developer.apple.com/documentation/appkit/nsspellchecker)) / **`ISpellChecker`** ([docs](https://learn.microsoft.com/en-us/windows/win32/api/spellcheck/nn-spellcheck-ispellchecker)) | macOS / Windows desktop (not shipped today: `nativeDistributions` has only `linux {}`) | Very good, OS dictionaries, user dictionary of the OS | Local | OS APIs: **yes** | None | M each (JNA/ObjC or COM). [PlatformSpellCheckerKt](https://klibs.io/project/Wavesonics/PlatformSpellCheckerKt) (MIT, Android/JVM/iOS) wraps these and could be borrowed from or used; on Linux it shells out to an installed `hunspell` binary, which Enchant does better. |
| **Hunspell-compatible engine in wasm**: [spellbook](https://github.com/helix-editor/spellbook) (Rust, Nuspell port, used by Helix) compiled to wasm, or Hunspell C via Emscripten | Web (and could be every platform) | Hunspell quality | Local, after the dictionary download | spellbook MPL-2.0, Hunspell tri-licence: **yes** | wasm module ~hundreds of KB; dictionaries a few MB per language (download once, cache); RAM tens of MB in a Worker (measure on iPad) | M–L: build the wasm, a small JS glue in a Web Worker, Kotlin/wasm ↔ JS interop, caching |
| **[nspell](https://github.com/wooorm/nspell)** (pure JS, Hunspell-like) | Web | Good for English; supports most but not all Hunspell features; known to be slow to load large affix files | Local | MIT: **yes** | Largest RAM of the options for German (measure) | S–M; quickest web prototype, likely replaced by wasm |
| **[SymSpellKt](https://klibs.io/project/Wavesonics/SymSpellKt)** (Kotlin Multiplatform incl. wasm) | All, in common code | Good for English typos; **poor for German** (frequency word list, no affix or compound rules: every compound not in the list is "wrong") | Local | MIT: **yes** | Word list + precomputed deletes: large RAM for big lists | S; tempting as one common engine, not good enough for German |
| **LanguageTool** ([repo](https://github.com/languagetool-org/languagetool), [HTTP server](https://dev.languagetool.org/http-server)) | Any client via HTTP; embeddable only on JVM desktop | Best of the list for German and English, **plus grammar and style**; its own spellers (Hunspell/morfologik-based) | Local server: fully local. Public cloud API: text leaves the device (never a default). | LGPL-2.1+: **yes** | Java, **514 MB RSS** measured for the server running on this machine; 1 GB heap per language suggested, more for several; optional n-gram data is GBs | M as a client (POST `/v2/check`, map `matches` to raw ranges); embedding in the desktop app: no (RAM, startup) |
| **[Harper](https://github.com/Automattic/harper)** (Rust, Apache-2.0, has wasm/JS builds) | All | Fast, local grammar + spelling, **English only** | Local | Apache-2.0: **yes** (compatible with AGPLv3) | Small | Worth revisiting for English grammar on the iPad if German support appears |
| **Browser-native spellcheck** | — | — | — | — | — | Not reachable (§1). |

### Web download size (S2)

Today's web app transfers about **6.5 MB** Brotli on a first visit (app `.wasm` 3,747 KB, Skia 2,347 KB, SQLite
344 KB, `hiki.js` 120 KB; docs/web-load-perf.md). Spellcheck would add:

| Piece | Raw | gzip -9 | Brotli 11 | Source |
|---|---|---|---|---|
| `de_DE.dic` + `.aff` (igerman98, Arch `hunspell-de`) | 1,137 KB | 337 KB | **269 KB** | measured here |
| `en_US.dic` + `.aff` (SCOWL "large", Arch `hunspell-en_us`) | 846 KB | 296 KB | **257 KB** | measured here |
| Engine `.wasm` + JS glue (spellbook or Hunspell/Emscripten) | ~0.5–1.2 MB | | **~0.2–0.5 MB** | estimate, not measured |
| **Total for de + en** | | | **~0.7–1 MB** (+11–15 %) | |

It does not slow the first paint: the engine and the chosen languages' dictionaries are fetched in a Worker once the
editor is up, only when Check spelling is on, and the service worker caches them (versioned, immutable). A user who
writes only English downloads only `en`. Shipping the dictionaries inside the app bundle (compose resources) would
instead add them to every first visit: don't.

nlprule (G1) is bigger: 0.3–6.5 MB per language, 4.4 MB for German, plus 1.2 MB for the engine;
it would be a separate opt-in download.

### Between Hunspell and LanguageTool

Hunspell knows words, not context: it misses real-word errors (*das/dass*, *seid/seit*, *wieder/wider*,
*their/there*), and its suggestion order is mediocre. LanguageTool fixes both but needs a JVM and ~0.5–1 GB. What
sits in between:

| Option | What it adds over Hunspell | de? | Weight | Licence | Verdict |
|---|---|---|---|---|---|
| **[nlprule](https://github.com/bminixhofer/nlprule)** ([crate](https://docs.rs/crate/nlprule/latest)) | LanguageTool's grammar rules reimplemented in Rust: ~90 % of LT's German rules, plus tokenizer, POS tagging, disambiguation. No JVM. Runs natively (JVM/Android via JNI, or as wasm in a Worker). | **yes** (and en, es) | Rule + tokenizer binaries, several MB per language; RAM tens of MB (measure) | Code MIT/Apache-2.0; rule data LGPL-2.1 (from LT): compatible | **Best candidate.** Caveats: rules frozen at LanguageTool 5.2 (2021), little activity since, so Hiki would own any fixes; no n-gram "confusion" model (LT's best real-word detection needs GBs of n-grams anyway). Use it for grammar, keep Hunspell for spelling. |
| **Hunspell + Hiki's own suggestion ranking** | Re-rank Hunspell's suggestions by word frequency and keyboard distance; a handful of hand-written German/English confusion rules (*das/dass* after a comma, …). | yes | A frequency list, ~1 MB per language | Depends on the list (check: many are CC-BY-SA) | Cheap, worth doing in S1/S2 whatever else is chosen. |
| **[JamSpell](https://github.com/bakwc/JamSpell)** | Context-aware correction with a trigram language model (picks the suggestion that fits the neighbouring words). | Only en/ru/uk models are free; German needs our own training (corpus licence question) | C++; models tens of MB | MIT code | Interesting for suggestion quality, not for flagging grammar; training and hosting a German model is a project of its own. |
| **[Harper](https://github.com/Automattic/harper)** | Fast grammar + spelling, wasm. | **no** (English only; other languages "planned") | Small | Apache-2.0 | Revisit if German lands. |
| **Nuspell / spellbook** | Hunspell rewrites: faster, same dictionaries, same accuracy. | yes | Like Hunspell | LGPL-3 / MPL-2 | Engine choice, not smarter. |
| Small neural correction models (T5/ByT5-size, ONNX) | Context-aware correction. | some | 100s of MB, slow on an iPad | varies | Too heavy for the goal. |
| LanguageTool core embedded in the desktop JVM, de + en only | Full LT minus n-grams. | yes | Still ~200–400 MB heap, slow start | LGPL | Not lighter enough; and only desktop. |

#### nlprule in detail (checked 2026-12-24)

- **Upstream** ([bminixhofer/nlprule](https://github.com/bminixhofer/nlprule)): not archived, 682 stars, 30 open
  issues, but the **last code release is 0.6.4 (2021-04-24)** and the last commit 2022-02-04. Effectively
  unmaintained. Languages: **de, en, es** only (`build/languages.txt`), rules from LanguageTool 5.2.
- **Size of the code** (shallow clone, `wc -l` on `*.rs`): **~11,200 lines of Rust** in total; the library itself
  (`nlprule/src`) is **~9,500**, the build tool ~760, Python bindings ~710 (+ ~740 lines of Python build scripts).
  Small enough to own and patch.
- **Data per language** (release 0.6.4, gzip): de 2.4 MB (rules 592 KB + tokenizer 1,826 KB), en **8 MB** (rules
  980 KB + tokenizer 6,997 KB: the English POS dictionary), es 2.4 MB. These would be the web download per language
  for grammar.
- **Wasm:** the default regex engine is Oniguruma (C); the pure-Rust `regex-fancy` feature exists for wasm. Shown to
  work in a browser together with Hunspell by [notesphere](https://github.com/SammyTourani/notesphere) (small
  project), and a Rust LanguageTool-API server on it exists ([ltapiserv-rs](https://github.com/cpg314/ltapiserv-rs),
  nlprule + SymSpell). [cargo-spellcheck](https://github.com/drahnr/cargo-spellcheck) (361 ★) still depends on it.
- **Forks** (47; checked those pushed since 2025 with commits ahead of upstream):
  - [**alexvinasdev/nlprule**](https://github.com/alexvinasdev/nlprule), branch `all-languages`: **110 commits
    ahead**, ~30,700 lines of Rust. Claims **all 35 LanguageTool 6.5 languages**, 100 % of LT's XML rules
    (28,503), the Java built-in rules LT fires, 14 ported spellers (incl. German with compound splitting), and
    per-language agreement with a local LT 6.5 of 0.85–1.0 (de 0.97, en 0.94; README table). The claims are
    impressive but **unproven**: one person, account created 2026-05, 0 stars, all work done between 2026-09-28 and
    2026-10-07 and nothing since, and the build inputs and verification tools live in a "companion repo" that is not
    linked. No ngram-based rules (same as upstream). The last commit adds a Hunspell FFI (C), which matters for wasm.
  - [Soflutionltd/nlprule](https://github.com/Soflutionltd/nlprule): 7 commits ahead (2026-12), French rules only.
  - The rest are untouched copies or dependency bumps (hyperexponential: `onig` 6.5).
  - **No fork is an active, community-maintained successor.**
- **What this means for Hiki:** taking nlprule means vendoring it (Apache-2.0/MIT code, LGPL-2.1 rule data) and
  owning it. The alexvinasdev branch is worth a spike precisely because it would answer "more than de/en", but it must
  be verified against LanguageTool on our own German and English sample texts before trusting the README.

#### Hands-on test of the alexvinasdev fork (2026-12-24)

Built locally from branch `all-languages` (shallow clone, scratch directory, nothing in the repo), with build data
generated from the LanguageTool **6.9** that Eloquent ships (the fork was verified against 6.5). Same 20 German and
20 English sentences (11 German and 12 English with deliberate errors, the rest correct) checked by nlprule and by Eloquent's
LanguageTool on `localhost:8081`.

**Getting it to build:** `cargo build` fails unless the `zh,ja` features are on (unconditional CJK code), and
`make_build_dirs.py` crashed on `MULTITOKEN_LISTS`, which a rewrite deleted (the branch `main` still has it; patched
locally). The compiled language data is **not published** anywhere. Both are fixable, but they confirm that nobody
else is building this branch.

**Size and cost** (measured):

| | German | English | Upstream nlprule 0.6.4, for comparison |
|---|---|---|---|
| `rules.bin` + `tokenizer.bin`, raw | 92.7 MB | 42.8 MB | — |
| … Brotli 9 (web download) | **17.2 MB** | **7.6 MB** | de 2.4 MB, en 8 MB (gzip) |
| … zstd 19 | 15.6 MB | 6.9 MB | |
| Peak RAM (load + 20 sentences, native) | **397 MB** | **206 MB** | |
| Load + check 20 sentences | 1.4 s | 0.6 s | |
| Compile per language (build machine) | 165 s | 54 s | |

The German data grew from 0.6 MB to 85 MB raw, mostly because words and rules were stored wastefully. (An earlier version
of this document blamed the cloning of rules; that was wrong.) The native binary was 84 MB, almost all of it the Chinese/Japanese dictionaries (Jieba, IPADIC) that the `zh,ja`
features embed; without them the code is a few MB. For comparison, the whole web app transfers ~6.5 MB today, and
Eloquent's LanguageTool with *all* its languages uses ~585 MB RSS. **So de + en in this fork (~600 MB, ~25 MB
download) are not lighter than LanguageTool**; only the JVM is gone.

**Accuracy** on the test sentences:

| | German | English |
|---|---|---|
| LanguageTool finds | 10 | 11 |
| nlprule finds the same issue | 7 (*seit/seid*, *nach Hause*, *wegen des*, comma, *sehr, sehr*, *im im*, *gehte* flagged) | 9 |
| Missed what LT finds | *den Frau* (agreement), *als wie* | *He don't*, the word repeat (flagged a/an instead) |
| False alarms on correct text | **1** ("Seit gestern regnet es ununterbrochen." → "es ununterbrocht") | 0 |
| Nonsense suggestions | 3, all from the fork's ported `DE_VERBAGREEMENT` ("er morgt", "Er gehtt", "es ununterbrocht") | 0 |
| Missed by both | *das/dass*, *Kinder spielt* | *Their going*, *by a laptop* |

English is close to LanguageTool. German is good on the classic rules but the fork's own port of the Java verb
agreement rule is broken, and nonsense suggestions on correct sentences are exactly what makes users switch a
grammar checker off. (Part of the difference may come from building against LT 6.9 instead of 6.5.)

**Verdict on that fork:** too heavy and too buggy to ship, but it proved that LanguageTool's rules run without a JVM.
We therefore made our own fork from it.

#### Our fork (2026-12-24)

[Tear4Pixelation/nlprule](https://github.com/Tear4Pixelation/nlprule), branch `slim`, public. It has the rules and
dictionaries of LanguageTool 6.9-SNAPSHOT, ported spell checkers and Java rules, and packed data. No words or rules were
dropped to make it smaller.

| | alexvinasdev fork | Our fork |
|---|---|---|
| German, download | ~17 MB | **4.4 MB** |
| German, memory | ~400 MB (native) | **~90 MB** (wasm, in Node) |
| "Ich sehe den Frau." | missed | "die Frau" |

**Download of other languages** (Brotli): English 2.6 MB, French 2.5, Spanish 2.9, Polish 3.8, Portuguese 3.6, Russian
2.9, Ukrainian 3.8, Catalan 4.2, Italian 0.6, Swedish 0.8, Danish 0.6. The largest are Dutch (6.5) and Irish (5.6). The
engine itself is 1.2 MB as wasm, for all languages.

**Quality**, compared with a LanguageTool server on 3,000 natural sentences per language. This says how close both are,
not how many mistakes there really are:

| | LanguageTool finds | We find the same | Only we find |
|---|---|---|---|
| German | 217 | 195 | 4 |
| English | 658 | 643 | 2 |
| French | 217 | 206 | 2 |
| Spanish | 228 | 228 | 0 |
| Italian | 138 | 138 | 0 |
| Polish | 249 | 249 | 0 |
| Dutch | 125 | 122 | 1 |

17 of the 22 which German misses are one style rule about neighbouring sentences which start with the same word. That comes
from the test: the server got many unrelated sentences at once, our fork one at a time.

**Corrections:** with 400 made-up typing mistakes per language, the right word comes first about as often as in
LanguageTool in English (340), French (287), Spanish (334), Dutch (338), Italian (260), Polish (329) and Portuguese (331).
In German, LanguageTool often suggests nonsense ("vesuchte" → "besuchte"), so our fork sorts corrections in its own way:
298 and 315 right in two sets of 400, LanguageTool 231 and 240.

**In the browser** (measured in Node, **not yet on the iPad**): the results are the same as those of the native library
in all 18 languages tried. German needs 81–92 MB of memory, English about 60, French and Dutch about 100, and 2–4 ms per
sentence. The first start takes 1–4 s to unpack; if Hiki stores the unpacked data on the device (16 MB for German), later
starts take less than 0.1 s.

**Limits:**
- Chinese and Japanese find only a part and need larger builds. Crimean Tatar has no spelling for Cyrillic text,
  Lithuanian no spelling at all. Malayalam could not be compared.
- Easily confused words which need LanguageTool's 8 GB of n-gram data are not found.
- **Licences:** the code (LGPL-2.1-or-later, MIT/Apache-2.0) fits Hiki's AGPL. Many dictionaries are GPL, so Hiki has to
  name them and link to the sources. **Khmer must not be shipped** (its word data is only for non-commercial use), and
  **Irish** must be clarified first (GPL-2.0, "or later" is not stated).
- We maintain it: new LanguageTool rules need a new build of the data and a comparison (`scripts/try.sh`).

**In Hiki:** the C interface (`ffi`) takes a text and returns matches with UTF-16 offsets, which are Kotlin's string
offsets, so they map directly to `SpellIssue`. It has only been tested as wasm; the libraries for Android and iOS are not
built yet. The server only serves the files, like other static files; the text never leaves the device. Languages are
loaded on demand, and two languages at once need the memory of both.

#### Web: the worker and its files (2026-12-25)

`app/web-spelling/` (npm package `hiki-spelling-worker`, bundled like the SQLite worker): `client.js` is the page's side
(languages, states, workers), `worker.js` runs the engine, `install.js` downloads, `store.js` stores. Kotlin only
translates (`SpellEngine.wasmJs.kt`).

- **What is fetched when.** Once per start the manifest (names, variants, sizes; about 3 KB). The engine and a language
  only in `download`. The service worker knows only the bundle, so it never caches them; the few KB of worker script are
  part of the bundle, which checking offline needs.
- **`languages` is empty until the stored files and the manifest were read**, and changes together with `states`: read it
  again on every emission. A server without the files (404) leaves both empty; there is no `null` engine, as that is not
  known when the app starts.
- **Server:** `GET /spelling/manifest.json` (revalidated) and `/spelling/<version>/<file>` (immutable), from
  `web/spelling/`, public like the bundle, streamed, with the bundle's Content-Security-Policy. Every file exists only as
  `.br` and `.gz`; the version is a hash of all contents. `downloadBytes` are the sizes in the encoding the manifest came
  in, so they are the transferred bytes.
- **Storage:** Cache Storage (`hiki-spelling-1`), not OPFS: a `put` is all or nothing, tabs can read and write at once,
  and the offline app depends on it already. Files are named by their sha-256, checked on download, and count only once
  the language's record is written, as the last step. Stored is the unpacked form with all variants; if it doesn't fit, the
  packed one; if that doesn't fit, `Failed` and nothing stays.
- **Two tabs:** a Web Lock lets one install at a time, the other tab finds the files. Its state stays at 0 % meanwhile.
- **Eviction** by the browser shows as `NotDownloaded` at the next start, or when a check needs the files.
- **Signing out keeps the files:** they are public and hold no user data, like the app's own cache.
- **New data:** offered, never downloaded by itself (ui-spelling.md "The question"). A stored language's record names its
  engine, tokenizer and rules by sha-256, and it is always loaded with that engine, also beside languages of other
  versions (one engine instance per version). The new record is written when everything has arrived; only then are files
  deleted which no record names. Not covered: a new app version whose JS can't call an old engine's C interface.
- **Cancel** ends the transfer itself (the download worker is terminated). Files which had arrived whole stay for the next
  attempt.
- **Memory:** downloading and unpacking run in a worker of their own, which ends. The checking worker holds at most two
  languages; it is replaced after `release`, `remove`, an update, and when changes of language made its memory grow.

**Measured** (headless, on a desktop computer with other builds running; two to three times as long when it was fully busy. WebKit is Playwright's
build for Linux, **not Safari on an iPad**):

| | Chromium 149 | WebKit 27.2 |
|---|---|---|
| Download (5.4 MB), unpack, store German; local server | 6.3 s | 7.5 s |
| Second start, offline: load and first check | 1.5 s | 1.4 s |
| Next check | 12 ms | 6 ms |
| Engine memory, German | 59 MB, 74 after a misspelled word | the same |
| German and English | 80 MB (89 with misspelled words) | 80 MB |

In CPU time (Node): unpacking German 5.9 s, loading the unpacked form 0.2 s, but **the first check 1.3 s**, as the engine
prepares its rules then. So a later start is not the "less than 0.1 s" above. The memory is the WebAssembly memory only,
without the browser's compiled code.

**Languages overall.** German and English are enough for the user today, not for Hiki in general. The two layers
differ:
- **Spelling** scales to almost every language for free: Hunspell dictionaries exist for ~100 languages
  ([LibreOffice/dictionaries](https://github.com/LibreOffice/dictionaries)), Android's system checker and Enchant use
  whatever the device has. The server would serve any language the organization enables (S2), each a few hundred KB.
- **Grammar** is the limited one: our fork has about 30 languages, like LanguageTool, some with only a few rules. So grammar is offered per language where a rule set exists, and simply absent elsewhere.

So the order is: **our nlprule fork (G1) for both → Hunspell (S1/S2) only where it is too heavy → a self-run
LanguageTool by URL (optional, desktop)**.

### Dictionaries (when Hiki ships or serves them)

- **English**: SCOWL-based `en_US`/`en_GB` ([wordlist.aspell.net](http://wordlist.aspell.net/), [LibreOffice/dictionaries](https://github.com/LibreOffice/dictionaries)): permissive, MIT/BSD-like.
- **German**: igerman98 by Björn Jacke ([j3e.de](https://www.j3e.de/ispell/igerman98/)), the source of
  `hunspell-de` and of [`dictionary-de`](https://github.com/wooorm/dictionaries): **GPL-2.0 or GPL-3.0** (or the
  OASIS licence, unmodified only) ([Debian copyright](https://metadata.ftp-master.debian.org/changelogs/main/i/igerman98/stable_hunspell-de-de.copyright)).
  Taking it under GPL-3.0 is compatible with distributing alongside AGPL-3.0 code (GPLv3 §13). Add it to
  `deploy/THIRD-PARTY-NOTICES.txt` with a source link when the server serves it.
- On Linux and Android nothing is bundled: system dictionaries are used.

### Per platform, in short

| | Recommended engine | Fallback |
|---|---|---|
| Linux desktop | Enchant (system Hunspell/Nuspell dicts) | If no dictionary for a language is installed: say so in Settings ("Install hunspell-de"), or later the wasm/JVM engine with server-served dictionaries |
| Android | System `SpellCheckerSession` | — |
| Web / iPad | Hunspell-compatible wasm in a Worker, dicts from the Hiki server | nspell for the prototype |
| Windows / macOS | `ISpellChecker` / `NSSpellChecker` (when those builds exist) | — |
| Grammar, any | LanguageTool by URL (opt-in) | Harper for English, later |

## 3. A server-side option

**Could the server check spelling?** Technically yes, but it should not be the *spelling* engine: every keystroke
pause would be a round trip, it fails offline (Hiki is offline-first), and the server is a small Kotlin/Native
binary in a read-only container with `cap_drop: ALL`, where a Java LanguageTool does not belong.

**What the server should do instead:**

1. **Serve dictionaries** (S2): static, versioned, `Cache-Control: immutable` files such as
   `/static/dictionaries/de_DE.{aff,dic}`, so the web client downloads them from the same origin and never from a CDN.
   Cheap, no CPU, keeps everything on the user's own server.
2. ~~Proxy grammar to a LanguageTool sidecar.~~ **Rejected (user, 2026-12-24):** the server is light on purpose, and
   a LanguageTool would cost ~0.5–1 GB RAM per language. Grammar runs on the client instead (nlprule, §2), or in a
   LanguageTool the user runs on their own machine.

**Where LanguageTool runs today, on this machine:** it is not a system service. The Flatpak app **Eloquent**
(`re.sonny.Eloquent`, a GNOME proofreading app) starts `languagetool-server.jar` on `localhost:8081` with
`--allow-origin` and keeps it running (585 MB RSS on 2026-12-24). The desktop app could use such a local server by URL
(open question 4); the iPad cannot reach it (another device, and http on the LAN is blocked for the web app).

## 4. UI (Material 3 Expressive; described, no mockup yet)

**Squiggles.** A wavy underline under the word's glyphs, 1.5 dp stroke, drawn in `drawBehind` with the find
highlights, in `colorScheme.error` for spelling and `colorScheme.tertiary` for grammar/style (G1). Drawn in the
active field and in inactive blocks (same raw → layout mapping as find). Not drawn:
- on the word the caret is in or at the end of while typing (flag it once the word is ended or the caret leaves);
- in read-only pages and published pages;
- inside code blocks, inline code, math (block and inline), URLs and link targets, `[[page]]` links and their chips,
  mentions, dates, inline formulas `{= … }`, tags, email addresses, words with digits, ALL-CAPS words (option), and
  the Markdown markers themselves. The tokenizer works on `InlineParser.parse(text)` spans, so every one of these is
  a span kind Hiki already knows.

**Correcting.**
- Right-click (desktop), long press (touch) or the context-menu key on a flagged word: the editor's context menu
  gets a first group *Spelling*: up to five suggestions as items (the first one emphasised), then
  **Add to dictionary**, **Ignore** (this word, this page, until reload), and for grammar matches the rule's short
  message as supporting text. The existing Edit / Format / Block groups follow.
- A click in an inactive block activates it as today; the menu needs the block active, as every editor command
  does.
- Keyboard: a command-palette entry "Spelling: Next misspelling" and "Spelling: Show suggestions" (proposed
  shortcut Ctrl/⌘+. at the caret, to be checked against existing bindings).
- Replacing a word is one ordinary edit (one undo step, normal operation, syncs like typing).

**Settings → Editing → Spelling** (replaces today's one switch):
- *Check spelling* (on/off, per device as today).
- *Keyboard autocorrect* (Android/iPad only): today's meaning of the switch, split off, because squiggles and the
  keyboard's autocorrect are different things.
- *Languages*: chips, e.g. German + English. A word is accepted if **any** chosen language knows it (the usual
  choice for bilingual writers, and it needs no language detection). Per platform, only languages whose dictionary
  is available are offered (Linux: installed; web: served).
- *Personal dictionary*: list with remove buttons; per account (S3: synced).
- *Grammar (LanguageTool)* (G1): Off / This organization's server (when the owner enabled it) / Custom URL, with a
  line saying where text is sent.

**Language per page or workspace** (later, if wanted): a page-level "Language" (property or page setting) that
overrides the user's languages, and a workspace default. Not needed for S0–S2.

**Engine and performance notes.** Check only blocks that are composed (visible), debounced ~300 ms after typing
pauses, off the main thread (Worker on web); cache results by (block text, languages). A whole long page is checked
lazily as it scrolls. Personal and ignored words are filtered in common code, so every engine behaves the same.

## 5. Recommendation, phased

See the table in the summary. Shape of the common seam (sketch, `commonMain`):

```kotlin
/** One misspelled or questionable stretch, in raw block-text offsets. */
data class SpellIssue(val rawRange: IntRange, val kind: SpellIssueKind, val suggestions: List<String>, val message: String? = null)

enum class SpellIssueKind { Spelling, Grammar }

interface SpellEngine {
    /** Languages this device can check, e.g. "de-DE", "en-US". */
    suspend fun availableLanguages(): List<String>
    /** Words of [words] that no language in [languages] accepts, with suggestions. */
    suspend fun check(words: List<String>, languages: List<String>): Map<String, List<String>>
}

/** Splits a block into checkable words (skipping code, math, URLs, mentions, chips…) and maps results back. */
class BlockSpellChecker(private val engine: SpellEngine, private val personalDictionary: PersonalDictionary) {
    suspend fun issuesIn(blockText: String, languages: List<String>): List<SpellIssue> = TODO()
}
```

`expect fun platformSpellEngine(): SpellEngine?` per target (Enchant / `SpellCheckerSession` / wasm worker), and a
separate `GrammarChecker` for LanguageTool that returns `SpellIssue`s of kind `Grammar` for whole paragraphs.

Testing: the tokenizer and the range mapping are pure common code (unit tests); one UI screenshot test for the
squiggle in active and inactive blocks, light and dark; the engines get small targeted tests per platform.

## Open questions for the user

1. **Scope first:** S0, then G1 with a test on the iPad, S1/S2 only as a fallback: agreed?
2. **Languages:** check against all chosen languages at once (German + English together), or one language per
   page/workspace?
3. **Personal dictionary:** per account and synced across devices (recommended), and do you also want a
   **workspace dictionary** for shared names and jargon?
4. **Engine:** S0 and then our nlprule fork everywhere, after a memory test on the iPad: agreed? And should the desktop
   app also offer "use a LanguageTool at this URL" (e.g. Eloquent's `localhost:8081`)? (Server-side LanguageTool:
   decided no, 2026-12-24.)
5. **Linux without dictionaries:** acceptable to say "install hunspell-de" in Settings, or should the desktop app
   fall back to dictionaries downloaded from the Hiki server?
6. **Where else:** besides block text, check page titles, comments and table cells (recommended: titles and
   comments in S0, table cells later)? Never in code, math, property values?
7. **iPad keyboard autocorrect:** should someone verify on the iPad whether iOS autocorrect already acts on the
   hidden input (and whether it should be switched on or off there)?

## Sources

- Compose web text input internals: docs/ime-web-research.md (this repo).
- Chrome, EditContext and canvas spellcheck: <https://developer.chrome.com/blog/introducing-editcontext-api>,
  MDN <https://developer.mozilla.org/docs/Web/API/EditContext_API>.
- Compose text fields and spellcheck: <https://slack-chats.kotlinlang.org/t/26771103/is-there-a-spellchecker-for-compose-text-input-field-thats-s>,
  <https://klibs.io/project/Wavesonics/ComposeTextEditorLibrary>.
- Android: <https://developer.android.com/reference/android/view/textservice/SpellCheckerSession>.
- macOS: <https://developer.apple.com/documentation/appkit/nsspellchecker>; Windows:
  <https://learn.microsoft.com/en-us/windows/win32/api/spellcheck/nn-spellcheck-ispellchecker>.
- Enchant: <https://github.com/rrthomas/enchant>; Hunspell: <https://github.com/hunspell/hunspell>; JNA:
  <https://github.com/java-native-access/jna>.
- spellbook: <https://github.com/helix-editor/spellbook> (<https://docs.rs/crate/spellbook/latest>); nspell:
  <https://github.com/wooorm/nspell>; dictionaries: <https://github.com/wooorm/dictionaries>,
  <https://github.com/LibreOffice/dictionaries>, <http://wordlist.aspell.net/>.
- igerman98 licence: <https://www.j3e.de/ispell/igerman98/>,
  <https://metadata.ftp-master.debian.org/changelogs/main/i/igerman98/stable_hunspell-de-de.copyright>.
- SymSpellKt: <https://klibs.io/project/Wavesonics/SymSpellKt>; PlatformSpellCheckerKt:
  <https://klibs.io/project/Wavesonics/PlatformSpellCheckerKt>.
- LanguageTool: <https://github.com/languagetool-org/languagetool>, <https://dev.languagetool.org/http-server>,
  RAM reports <https://forum.languagetool.org/t/ram-consumption/7946>,
  <https://forum.languagetool.org/t/operating-languagetool-resources-and-configuration/11712>; local measurement:
  `languagetool-server.jar` on this machine, 514 MB RSS (`ps`, 2026-12-19).
- Harper: <https://github.com/Automattic/harper>, languages: <https://writewithharper.com/>.
- nlprule: <https://github.com/bminixhofer/nlprule>, <https://docs.rs/crate/nlprule/latest>; JamSpell:
  <https://github.com/bakwc/JamSpell>.
- Dictionary sizes: `/usr/share/hunspell/{de_DE,en_US}.{aff,dic}` on this machine, `gzip -9` and `brotli -q 11`
  (2026-12-24). Web bundle sizes: docs/web-load-perf.md.
