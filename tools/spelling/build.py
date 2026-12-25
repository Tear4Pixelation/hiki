#!/usr/bin/env python3
"""Builds the spelling engine for every platform and collects it with the data of all languages (README.md).

build.py engine <platform>...   builds the engine, one platform after the other. Several runs can work in parallel.
build.py collect                writes everything into <output>/<version>/ and its manifest.json also next to this file.
"""
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
ANDROID_API = 26

# code: (its own name, English name). Left out: Khmer (its licence forbids commercial use), Irish, Belarusian
# and Persian (unclear licences), Chinese and Japanese (find too little), Malayalam and Lithuanian (no spelling).
LANGUAGES = {
    "ar": ("العربية", "Arabic"),
    "ast": ("Asturianu", "Asturian"),
    "br": ("Brezhoneg", "Breton"),
    "ca": ("Català", "Catalan"),
    "crh": ("Qırımtatarca", "Crimean Tatar"),
    "da": ("Dansk", "Danish"),
    "de": ("Deutsch", "German"),
    "el": ("Ελληνικά", "Greek"),
    "en": ("English", "English"),
    "eo": ("Esperanto", "Esperanto"),
    "es": ("Español", "Spanish"),
    "fr": ("Français", "French"),
    "gl": ("Galego", "Galician"),
    "it": ("Italiano", "Italian"),
    "nl": ("Nederlands", "Dutch"),
    "pl": ("Polski", "Polish"),
    "pt": ("Português", "Portuguese"),
    "ro": ("Română", "Romanian"),
    "ru": ("Русский", "Russian"),
    "sk": ("Slovenčina", "Slovak"),
    "sl": ("Slovenščina", "Slovenian"),
    "sr": ("Српски", "Serbian"),
    "sv": ("Svenska", "Swedish"),
    "ta": ("தமிழ்", "Tamil"),
    "tl": ("Tagalog", "Tagalog"),
    "uk": ("Українська", "Ukrainian"),
}
VARIANT_NAMES = {
    "de-DE": "Germany",
    "de-AT": "Austria",
    "de-CH": "Switzerland",
    "en-US": "American",
    "en-GB": "British",
    "en-CA": "Canadian",
    "en-AU": "Australian",
    "pt-PT": "European",
    "pt-BR": "Brazilian",
}

# platform: (Rust target, file in the output)
PLATFORMS = {
    "web": ("wasm32-unknown-unknown", "engine/web/nlprule_ffi.wasm"),
    "linux-x86_64": ("x86_64-unknown-linux-gnu", "engine/linux-x86_64/libhiki_spelling.so"),
    "android-arm64-v8a": ("aarch64-linux-android", "engine/android/arm64-v8a/libhiki_spelling.so"),
    "android-armeabi-v7a": ("armv7-linux-androideabi", "engine/android/armeabi-v7a/libhiki_spelling.so"),
    "android-x86_64": ("x86_64-linux-android", "engine/android/x86_64/libhiki_spelling.so"),
    "ios-arm64": ("aarch64-apple-ios", "engine/ios/iosArm64/libnlprule_ffi.a"),
    "ios-simulator-arm64": ("aarch64-apple-ios-sim", "engine/ios/iosSimulatorArm64/libnlprule_ffi.a"),
}


def run(*command, **options):
    subprocess.run([str(part) for part in command], check=True, **options)


def java_home():
    home = os.environ.get("JAVA_HOME")
    return Path(home) if home else Path(shutil.which("javac")).resolve().parent.parent


def ndk_tools(ndk):
    if ndk is None:
        sdk = Path(os.environ.get("ANDROID_NDK_HOME") or Path.home() / "Android/Sdk/ndk")
        ndk = sdk if (sdk / "toolchains").exists() else max(sdk.glob("*/"), key=lambda path: [int(part) for part in path.name.split(".")])
    return next((ndk / "toolchains/llvm/prebuilt").iterdir()) / "bin"


def build_engine(platform, nlprule, ndk):
    """Returns the file of the platform in the build directory."""
    target, output = PLATFORMS[platform]
    # a directory for each platform, so that builds do not wait for each other
    target_dir = nlprule / "storage/target/hiki" / platform
    environment = dict(os.environ, CARGO_TARGET_DIR=str(target_dir))
    # the messages of errors contain the paths of source files, which must not show where this was built
    mappings = [(nlprule, "nlprule"), (Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo")), "cargo"), (Path.home(), "home")]
    # the last mapping which fits wins
    flags = [f"--remap-path-prefix={path}={name}" for path, name in reversed(mappings)]
    environment["CARGO_ENCODED_RUSTFLAGS"] = "\x1f".join(flags)
    clang = None
    if platform.startswith("android"):
        tools = ndk_tools(ndk)
        clang = tools / f"{target.replace('armv7-', 'armv7a-')}{ANDROID_API}-clang"
        variable = target.replace("-", "_")
        environment.update({f"CC_{variable}": str(clang), f"AR_{variable}": str(tools / "llvm-ar")})
        environment[f"CFLAGS_{variable}"] = f"-ffile-prefix-map={Path.home()}=home"
    elif platform.startswith("linux"):
        environment["CFLAGS"] = f"-ffile-prefix-map={Path.home()}=home"

    profile = "release-small" if platform == "web" else "release-native"
    # Oniguruma is faster, but needs a C compiler for the platform
    regex = "regex-fancy" if platform == "web" or platform.startswith("ios") else "regex-onig"
    crate_type = "cdylib" if platform == "web" else "staticlib"
    run("cargo", "rustc", "--quiet", "--locked", "-p", "nlprule-ffi", "--profile", profile, "--target", target, "--no-default-features",
        "--features", regex, "--crate-type", crate_type, cwd=nlprule, env=environment)
    built = target_dir / target / profile / ("nlprule_ffi.wasm" if platform == "web" else "libnlprule_ffi.a")
    if platform == "web" or platform.startswith("ios"):
        return built

    library = target_dir / "libhiki_spelling.so"
    options = ["-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-s", "-Wl,--gc-sections", "-Wl,--exclude-libs,ALL", "-Wl,-z,max-page-size=16384"]
    if clang is None:
        include = java_home() / "include"
        compiler, options = "cc", [*options, f"-I{include}", f"-I{include}/linux", "-static-libgcc"]
        system_libraries = ["-lpthread", "-ldl", "-lm"]
    else:
        compiler, system_libraries = clang, ["-ldl", "-lm", "-llog"]
    run(compiler, *options, TOOLS / "native/spelling_jni.c", built, *system_libraries, "-o", library)
    return library


def built_engine(platform, nlprule):
    target, _ = PLATFORMS[platform]
    target_dir = nlprule / "storage/target/hiki" / platform
    if platform == "web":
        return target_dir / target / "release-small/nlprule_ffi.wasm"
    if platform.startswith("ios"):
        return target_dir / target / "release-native/libnlprule_ffi.a"
    return target_dir / "libhiki_spelling.so"


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def describe(path, name):
    return {"file": name, "bytes": path.stat().st_size, "sha256": sha256(path)}


def compress(path, cache):
    """The file compressed with Brotli. It takes long, so the results are kept."""
    compressed = cache / f"{sha256(path)}.br"
    if not compressed.exists():
        temporary = compressed.with_suffix(".tmp")
        run("brotli", "--quality=11", "--lgwin=24", "--force", f"--output={temporary}", path)
        temporary.rename(compressed)
    return compressed


def collect(nlprule, data, output, incomplete):
    engines = {platform: built_engine(platform, nlprule) for platform in PLATFORMS}
    missing = [platform for platform, path in engines.items() if not path.exists()]
    if missing and not incomplete:
        sys.exit(f"Not built yet: {' '.join(missing)}. Run `build.py engine {' '.join(missing)}`, or add --incomplete.")
    engines = {platform: path for platform, path in engines.items() if platform not in missing}
    home = str(Path.home()).encode()
    for platform, path in engines.items():
        if home in path.read_bytes():
            sys.exit(f"{path} contains the path {home.decode()}")

    parts = {(code, part): data / f"{code}_{part}.bin" for code in LANGUAGES for part in ("tokenizer", "rules")}
    absent = [str(path) for path in parts.values() if not path.exists()]
    if absent:
        sys.exit(f"Missing: {', '.join(absent)}")
    rules = [parts[code, "rules"] for code in LANGUAGES]
    printed = subprocess.run(["node", TOOLS / "variants.mjs", engines["web"], *rules], check=True, capture_output=True, text=True)
    variants = json.loads(printed.stdout)

    cache = output / "compressed"
    cache.mkdir(parents=True, exist_ok=True)
    with ThreadPoolExecutor(os.cpu_count() // 2) as pool:
        compressed = dict(zip(parts, pool.map(lambda path: compress(path, cache), parts.values())))
        compressed_web = compress(engines["web"], cache)

    files = {}

    def add(path, name, brotli=None):
        files[name] = path
        entry = describe(path, name)
        if brotli is not None:
            files[f"{name}.br"] = brotli
            entry["brotli"] = describe(brotli, f"{name}.br")
        return entry

    languages = []
    for code, (name, english_name) in sorted(LANGUAGES.items(), key=lambda language: language[1][1]):
        codes = variants[f"{code}_rules.bin"]
        languages.append({
            "code": code,
            "name": name,
            "englishName": english_name,
            # one variant is no choice
            "variants": [{"code": variant, "englishName": VARIANT_NAMES[variant]} for variant in codes] if len(codes) > 1 else [],
            **{part: add(parts[code, part], f"languages/{code}_{part}.bin", compressed[code, part]) for part in ("tokenizer", "rules")},
        })
    engine = {
        platform: add(path, PLATFORMS[platform][1], compressed_web if platform == "web" else None) for platform, path in engines.items()
    }
    content = {"engine": engine, "languages": languages}
    version = hashlib.sha256(json.dumps(content, sort_keys=True).encode()).hexdigest()[:12]
    commit = subprocess.run(["git", "rev-parse", "HEAD"], cwd=nlprule, check=True, capture_output=True, text=True).stdout.strip()
    manifest = {"format": 1, "version": version, "source": {"repository": "https://github.com/Tear4Pixelation/nlprule", "commit": commit}, **content}

    destination = output / version
    if not destination.exists():
        temporary = output / f"{version}.tmp"
        shutil.rmtree(temporary, ignore_errors=True)
        for name, path in files.items():
            (temporary / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, temporary / name)
        temporary.rename(destination)
    text = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
    (destination / "manifest.json").write_text(text)
    (TOOLS / "manifest.json").write_text(text)
    size = sum(entry[part]["brotli"]["bytes"] for entry in languages for part in ("tokenizer", "rules"))
    print(f"{destination}: {len(languages)} languages, {size:,} bytes compressed; engines: {' '.join(engine)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--nlprule", type=Path, default=Path.home() / "Documents/AppDev/nlprule", help="the checkout of our fork")
    commands = parser.add_subparsers(dest="command", required=True)
    engine = commands.add_parser("engine")
    engine.add_argument("platforms", nargs="+", choices=PLATFORMS, metavar="platform", help=", ".join(PLATFORMS))
    engine.add_argument("--ndk", type=Path, help="default: $ANDROID_NDK_HOME, or the newest one in ~/Android/Sdk")
    collecting = commands.add_parser("collect")
    collecting.add_argument("--data", type=Path, help="with <code>_tokenizer.bin and <code>_rules.bin, default: storage/slim of the fork")
    collecting.add_argument("--output", type=Path, help="default: storage/hiki of the fork")
    collecting.add_argument("--incomplete", action="store_true", help="leave out platforms which are not built")
    arguments = parser.parse_args()
    nlprule = arguments.nlprule.resolve()
    if arguments.command == "engine":
        for platform in arguments.platforms:
            library = build_engine(platform, nlprule, arguments.ndk)
            print(f"{platform}: {library} ({library.stat().st_size:,} bytes)")
    else:
        collect(nlprule, arguments.data or nlprule / "storage/slim", arguments.output or nlprule / "storage/hiki", arguments.incomplete)


if __name__ == "__main__":
    main()
