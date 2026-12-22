#!/usr/bin/env python3
"""Builds the KaTeX fonts Hiki's math renders with (ui-math.md "Fonts"). Run from hiki/:

    python3 tools/fonts/build-katex-fonts.py

Hiki ships the fonts itself instead of depending on latex-fonts-katex, because five of that package's files are broken:
the italics say "Italic" only in their names (OS/2 fsSelection has REGULAR instead of ITALIC, head.macStyle is 0,
post.italicAngle is 0). Skia (desktop and web) then takes them for upright fonts and, asked for italic by the renderer,
slants them a second time. Hiki's copies of those five get ITALIC (and BOLD for bold italic) in fsSelection and
macStyle and the Computer Modern italic angle; glyphs, metrics and hinting are unchanged. The other fifteen are copied
as published.

Licence: SIL OFL 1.1 with Reserved Font Names (KaTeX_Main, KaTeX_Math, KaTeX_SansSerif, …). A Modified Version may not
keep them, so the five fixed italics are named "HikiTeX_…"; the unmodified files keep their names. The OFL text goes to
files/licenses/katex-OFL.txt. Compose loads the fonts by resource, so the internal names don't matter to rendering.

Source: latex-fonts-katex-jvm from Maven Central at the version below (the one latex-renderer in
gradle/libs.versions.toml was built with), checked against its SHA-256 and cached in tools/fonts/upstream/ (ignored).
Output: app/src/commonMain/composeResources/font/katex_*.ttf. No timestamps are written, so runs are reproducible.
"""
import hashlib
import io
import os
import sys
import urllib.request
import zipfile

from fontTools.ttLib import TTFont

LIBRARY_VERSION = "1.7.5"
JAR_URL = (f"https://repo1.maven.org/maven2/io/github/huarangmeng/latex-fonts-katex-jvm/{LIBRARY_VERSION}/"
           f"latex-fonts-katex-jvm-{LIBRARY_VERSION}.jar")
JAR_SHA256 = "109ea4b03a444910c25b4068f69afa50fe7b6ea3f15487b49114f4dc4ca132b6"
JAR_CACHE = f"tools/fonts/upstream/latex-fonts-katex-jvm-{LIBRARY_VERSION}.jar"
JAR_FONT_DIRECTORY = "composeResources/com.hrm.latex.fonts.katex.resources/font/"
OUTPUT_DIRECTORY = "app/src/commonMain/composeResources/font"
LICENSE_FILE = "app/src/commonMain/composeResources/files/licenses/katex-OFL.txt"
OFL_BODY_FROM = "app/src/commonMain/composeResources/files/licenses/inter-OFL.txt"

UNMODIFIED = [
    "katex_main_regular", "katex_main_bold", "katex_ams_regular", "katex_sansserif_regular", "katex_sansserif_bold",
    "katex_typewriter_regular", "katex_caligraphic_regular", "katex_caligraphic_bold", "katex_fraktur_regular",
    "katex_fraktur_bold", "katex_script_regular", "katex_size1_regular", "katex_size2_regular", "katex_size3_regular",
    "katex_size4_regular",
]
# file name -> (italic angle, bold)
ITALICS = {
    "katex_math_italic": (-14.04, False),
    "katex_math_bolditalic": (-14.04, True),
    "katex_main_italic": (-14.04, False),
    "katex_main_bolditalic": (-14.04, True),
    "katex_sansserif_italic": (-12.0, False),
}
RENAMES = {"KaTeX_Main": "HikiTeX_Main", "KaTeX_Math": "HikiTeX_Math", "KaTeX_SansSerif": "HikiTeX_SansSerif"}
FS_ITALIC, FS_BOLD, FS_REGULAR = 1 << 0, 1 << 5, 1 << 6
MAC_BOLD, MAC_ITALIC = 1 << 0, 1 << 1


def jar_bytes():
    if not os.path.exists(JAR_CACHE):
        os.makedirs(os.path.dirname(JAR_CACHE), exist_ok=True)
        with urllib.request.urlopen(JAR_URL) as response, open(JAR_CACHE, "wb") as cache:
            cache.write(response.read())
    with open(JAR_CACHE, "rb") as cache:
        data = cache.read()
    if hashlib.sha256(data).hexdigest() != JAR_SHA256:
        sys.exit(f"{JAR_CACHE}: SHA-256 differs from {JAR_SHA256}")
    return data


def rename(text):
    for original, replacement in RENAMES.items():
        text = text.replace(original, replacement)
    return text


def fix_italic(font, italic_angle, bold):
    os2 = font["OS/2"]
    selection = (os2.fsSelection & ~(FS_REGULAR | FS_BOLD)) | FS_ITALIC
    os2.fsSelection = selection | (FS_BOLD if bold else 0)
    font["head"].macStyle = MAC_ITALIC | (MAC_BOLD if bold else 0)
    font["post"].italicAngle = italic_angle
    # Names other than the copyright and licence lines (which must stay as they are) lose the Reserved Font Names.
    for record in font["name"].names:
        if record.nameID in (1, 3, 4, 6, 16, 17, 21, 22):
            record.string = rename(record.toUnicode())


def main():
    os.makedirs(OUTPUT_DIRECTORY, exist_ok=True)
    with zipfile.ZipFile(io.BytesIO(jar_bytes())) as jar:
        for name in UNMODIFIED:
            with open(os.path.join(OUTPUT_DIRECTORY, name + ".ttf"), "wb") as output:
                output.write(jar.read(JAR_FONT_DIRECTORY + name + ".ttf"))
            print("copied", name)
        copyright_lines = None
        for name, (italic_angle, bold) in ITALICS.items():
            font = TTFont(io.BytesIO(jar.read(JAR_FONT_DIRECTORY + name + ".ttf")), recalcTimestamp=False)
            if copyright_lines is None:
                copyright_lines = font["name"].getDebugName(13).split("with Reserved")[0].strip()
            fix_italic(font, italic_angle, bold)
            font.save(os.path.join(OUTPUT_DIRECTORY, name + ".ttf"))
            print("fixed", name)
    with open(OFL_BODY_FROM, encoding="utf-8") as inter_license:
        body = inter_license.read()
    body = body[body.index("This Font Software is licensed"):]
    reserved = ("with Reserved Font Names KaTeX_AMS, KaTeX_Caligraphic, KaTeX_Fraktur, KaTeX_Main, KaTeX_Math,\n"
                "KaTeX_SansSerif, KaTeX_Script, KaTeX_Size1, KaTeX_Size2, KaTeX_Size3, KaTeX_Size4 and KaTeX_Typewriter.")
    note = ("Modified Versions: HikiTeX_Main, HikiTeX_Math and HikiTeX_SansSerif are the KaTeX italics with their italic\n"
            "flags set by Hiki (hiki/tools/fonts/build-katex-fonts.py); the other KaTeX fonts are unmodified.")
    with open(LICENSE_FILE, "w", encoding="utf-8") as license_file:
        license_file.write(f"{copyright_lines}\n{reserved}\n\n{note}\n\n{body}")
    print("wrote", LICENSE_FILE)


if __name__ == "__main__":
    main()
