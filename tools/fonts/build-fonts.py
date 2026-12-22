#!/usr/bin/env python3
"""Builds the app's text fonts from fonts.json (ui-settings.md §2.1.1). Run from hiki/:

    python3 tools/fonts/build-fonts.py            # download (once), verify, subset, write the resources
    python3 tools/fonts/build-fonts.py --check    # also fail if a written file differs from the committed one
    python3 tools/fonts/build-fonts.py --only=noto-sans-symbols,noto-sans-symbols-2   # just these families

Reproducible and pinned:
- sources: a google/fonts commit and each file's git blob SHA-1 (checked against the bytes), or a release URL and its
  SHA-256, or a file in tools/fonts/sources/ and its SHA-256. Downloads are cached in tools/fonts/upstream/ (ignored).
- tools: fontTools at the version in requirements.txt (checked below); no timestamps are written into the fonts.

Each font: every variation axis but wght is pinned (fontTools.varLib.instancer; opsz at the font's default text size,
since Compose never sets it, which halves the files; "default" in fonts.json means the axis's default), then it is
subset to the Unicode ranges below (Latin, Latin Extended, Greek, Cyrillic, punctuation and the symbols the app uses),
keeping every OpenType layout feature (Inter's tnum and cv/ss, JetBrains Mono's ligatures) and the hinting. Output:
TTF in app/src/commonMain/composeResources/font/ (Compose resources need TTF/OTF, not woff2) and the OFL text in
app/src/commonMain/composeResources/files/licenses/, shipped with the fonts as the OFL requires.

A family whose licence has a Reserved Font Name (Raleway, Playfair Display, IBM Plex) is marked "unmodified": its files
are copied as published, since a subset would be a Modified Version that may not keep the name (OFL 1.1 §3).
"""
import hashlib
import io
import json
import os
import sys
import urllib.request
import zipfile

import fontTools
from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

HERE = os.path.dirname(os.path.abspath(__file__))
HIKI = os.path.dirname(os.path.dirname(HERE))
FONT_OUT = os.path.join(HIKI, "app/src/commonMain/composeResources/font")
LICENSE_OUT = os.path.join(HIKI, "app/src/commonMain/composeResources/files/licenses")
PDF_OUT = os.path.join(HIKI, "app/src/commonMain/composeResources/files/pdf")
# Web-only fonts loaded as bytes, not Compose resources (the colour emoji fallback), served as /fonts/<name>.
WEB_FONT_OUT = os.path.join(HIKI, "app/src/wasmJsMain/resources/fonts")
OUTPUT_DIRECTORIES = {"web-fonts": WEB_FONT_OUT}
UPSTREAM = os.path.join(HERE, "upstream")
SOURCES = os.path.join(HERE, "sources")

# Text: Basic Latin, Latin-1, Latin Extended A/B, IPA bits, spacing modifiers, combining marks, Greek, Cyrillic (+ supplement),
# Latin Extended Additional (Vietnamese), general punctuation, super/subscripts, currency, letterlike, number forms,
# arrows, math operators, misc technical (⌘ ⏎), geometric shapes, check marks, Latin Extended C/D, specials.
TEXT_RANGES = [
    (0x0000, 0x024F), (0x0250, 0x02AF), (0x02B0, 0x02FF), (0x0300, 0x036F), (0x0370, 0x03FF), (0x0400, 0x052F),
    (0x1E00, 0x1EFF), (0x2000, 0x206F), (0x2070, 0x209F), (0x20A0, 0x20CF), (0x2100, 0x214F), (0x2150, 0x218F),
    (0x2190, 0x21FF), (0x2200, 0x22FF), (0x2300, 0x23FF), (0x25A0, 0x25FF), (0x2713, 0x2717), (0x2C60, 0x2C7F),
    (0xA720, 0xA7FF), (0xFB00, 0xFB06), (0xFEFF, 0xFEFF), (0xFFFC, 0xFFFD),
]
# Code fonts also keep box drawing and block elements (tree output, tables in plain text).
MONO_EXTRA_RANGES = [(0x2500, 0x259F)]


def fail(message):
    sys.exit(f"build-fonts: {message}")


def check_tools():
    wanted = None
    with open(os.path.join(HERE, "requirements.txt")) as requirements:
        for line in requirements:
            if line.startswith("fonttools"):
                wanted = line.split("==")[1].strip()
    if fontTools.version != wanted:
        fail(f"fontTools {fontTools.version} found, {wanted} pinned in requirements.txt (pip install -r tools/fonts/requirements.txt)")


def git_blob_sha(data):
    return hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest()


def fetch(url, cache_name):
    path = os.path.join(UPSTREAM, cache_name)
    if not os.path.exists(path):
        os.makedirs(UPSTREAM, exist_ok=True)
        print(f"  download {url}")
        with urllib.request.urlopen(url) as response:
            data = response.read()
        with open(path + ".part", "wb") as part:
            part.write(data)
        os.replace(path + ".part", path)
    with open(path, "rb") as cached:
        return cached.read()


def google_fonts_file(commit, directory, name, blob_sha):
    url = f"https://raw.githubusercontent.com/google/fonts/{commit}/{directory}/{name}"
    data = fetch(url, f"{commit[:12]}-{directory.replace('/', '-')}-{name}")
    if git_blob_sha(data) != blob_sha:
        fail(f"{directory}/{name}: git blob {git_blob_sha(data)} != pinned {blob_sha}")
    return data


def sources_of(family, commit):
    """Returns ({source file name: bytes}, licence text bytes) for [family], verified."""
    source = family["source"]
    kind = source["kind"]
    if kind == "zip":
        archive = fetch(source["url"], os.path.basename(source["url"]))
        if hashlib.sha256(archive).hexdigest() != source["sha256"]:
            fail(f"{source['url']}: SHA-256 differs from the pinned one")
        with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
            return {source["member"]: zipped.read(source["member"])}, zipped.read(source["licenseMember"])
    if kind == "google-fonts":
        files = source.get("files") or {source["file"]: source["gitSha"]}
        data = {name: google_fonts_file(commit, source["dir"], name, sha) for name, sha in files.items()}
        return data, google_fonts_file(commit, source["dir"], "OFL.txt", source["licenseGitSha"])
    if kind == "local":
        data = {}
        for name, sha in source["files"].items():
            with open(os.path.join(SOURCES, name), "rb") as local:
                data[name] = local.read()
            if hashlib.sha256(data[name]).hexdigest() != sha:
                fail(f"sources/{name}: SHA-256 differs from the pinned one")
        with open(os.path.join(SOURCES, source["license"]), "rb") as licence:
            return data, licence.read()
    fail(f"unknown source kind {kind}")


def unicodes(mono, own_ranges=None, font=None):
    # A family with its own "ranges" (the symbol fallbacks) keeps just those: [["2600", "26FF"], ...]; "all" keeps every
    # code point the font maps (the emoji font).
    if own_ranges == "all":
        return sorted(font.getBestCmap().keys())
    if own_ranges:
        ranges = [(int(start, 16), int(end, 16)) for start, end in own_ranges]
    else:
        ranges = TEXT_RANGES + (MONO_EXTRA_RANGES if mono else [])
    return [code for start, end in ranges for code in range(start, end + 1)]


def build_one(data, pin_axes, mono, own_ranges=None, drop_tables=(), flavor=None):
    font = TTFont(io.BytesIO(data), recalcTimestamp=False)
    if pin_axes and "fvar" in font:
        defaults = {axis.axisTag: axis.defaultValue for axis in font["fvar"].axes}
        pins = {tag: defaults[tag] if value == "default" else value for tag, value in pin_axes.items() if tag in defaults}
        font = instancer.instantiateVariableFont(font, pins)
        # Round-trip: the instancer leaves lazily loaded tables (gvar) the subsetter can't index.
        pinned = io.BytesIO()
        font.save(pinned)
        font = TTFont(io.BytesIO(pinned.getvalue()), recalcTimestamp=False)
    options = subset.Options()
    options.layout_features = ["*"]
    options.name_IDs = ["*"]
    options.name_languages = ["*"]
    options.notdef_outline = True
    options.glyph_names = False
    options.recalc_timestamp = False
    options.drop_tables = [table for table in options.drop_tables if table not in ("STAT",)]
    subsetter = subset.Subsetter(options)
    subsetter.populate(unicodes=unicodes(mono, own_ranges, font))
    subsetter.subset(font)
    # Tables the subsetter keeps but the app never draws (the emoji font's SVG glyphs: Skia draws its COLRv1).
    for table in drop_tables:
        if table in font:
            del font[table]
    if flavor:
        # WOFF2's Brotli stream is deterministic for one brotli version (pinned in requirements.txt).
        font.flavor = flavor
    out = io.BytesIO()
    font.save(out)
    return out.getvalue()


def main():
    check_tools()
    check_only = "--check" in sys.argv
    # --only=id,id builds just those families (the others are neither downloaded nor written).
    only = next((argument.split("=", 1)[1].split(",") for argument in sys.argv if argument.startswith("--only=")), None)
    with open(os.path.join(HERE, "fonts.json")) as manifest_file:
        manifest = json.load(manifest_file)
    os.makedirs(FONT_OUT, exist_ok=True)
    os.makedirs(LICENSE_OUT, exist_ok=True)
    rows, total_in, total_out, mismatches = [], 0, 0, []
    for family in manifest["families"]:
        if only is not None and family["id"] not in only:
            continue
        if not family.get("approved", False):
            print(f"{family['name']}: not approved yet, skipped (nothing downloaded)")
            continue
        print(family["name"])
        files, licence = sources_of(family, manifest["googleFontsCommit"])
        targets = [(output, source_name, {}, FONT_OUT) for output, source_name in family["outputs"].items()]
        # Static instances (for the PDF export, which embeds TrueType outlines and can't vary them): name -> wght.
        targets += [(output, None, {"wght": weight}, PDF_OUT) for output, weight in family.get("staticInstances", {}).items()]
        for output, source_name, extra_pins, directory in targets:
            data = files[source_name] if source_name else next(iter(files.values()))
            # A Reserved Font Name (OFL 1.1 §3): a subset or instance is a Modified Version and may not keep the name,
            # so such a family ships byte for byte as published ("unmodified" in fonts.json).
            if family.get("unmodified", False):
                if extra_pins:
                    fail(f"{family['name']} must stay unmodified (Reserved Font Name) but asks for a static instance")
                built = data
            else:
                built = build_one(data, {**family.get("pinAxes", {}), **extra_pins}, family.get("mono", False), family.get("ranges"),
                                  family.get("dropTables", ()), family.get("flavor"))
            directory = OUTPUT_DIRECTORIES.get(family.get("outputDir"), directory)
            os.makedirs(directory, exist_ok=True)
            path = os.path.join(directory, f"{output}.{family.get('flavor', 'ttf')}")
            if check_only and (not os.path.exists(path) or open(path, "rb").read() != built):
                mismatches.append(path)
            with open(path, "wb") as written:
                written.write(built)
            rows.append((output, len(data), len(built)))
            total_in += len(data)
            total_out += len(built)
        with open(os.path.join(LICENSE_OUT, f"{family['id']}-OFL.txt"), "wb") as written:
            written.write(licence)
    print()
    for name, before, after in rows:
        print(f"  {name:32} {before / 1024:8.0f} KB -> {after / 1024:6.0f} KB")
    print(f"  {'total':32} {total_in / 1024:8.0f} KB -> {total_out / 1024:6.0f} KB")
    if mismatches:
        fail("not reproducible, these differ from the committed files: " + ", ".join(mismatches))


if __name__ == "__main__":
    main()
