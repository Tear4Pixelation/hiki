#!/usr/bin/env python3
"""Generates server/src/commonMain/kotlin/io/hiki/server/accounts/AuthIcons.kt: the Material Symbols Rounded glyphs the
served sign-in pages use (docs/ui-login.md "Delivery": a self-hosted Material Symbols subset), as SVG path data.

Run by hand when a page needs a new icon (the build never runs it):

    (from hiki/server) python3 scripts/generate-auth-icons.py [path to another MaterialSymbolsRounded[FILL,GRAD,opsz,wght].ttf]

The font is Google's official variable font (https://github.com/google/material-design-icons, Apache License 2.0).
Each glyph is instanced at exactly the axes the approved mockup renders (Protiki/login/login.css: `.icon` is
"FILL" 0, "wght" 400, "GRAD" 0, "opsz" 20; `.icon.s24` opsz 24; `.icon.fill` FILL 1; the checkbox's check wght 700)
and written in the coordinates of Google's own SVGs (viewBox "0 -960 960 960").
"""
import os
import sys
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen

# name -> variants; a variant is (key, FILL, opsz, wght). Keys: "" (FILL 0, opsz 20), "fill" (FILL 1, opsz 20),
# "s24" (FILL 0, opsz 24; the mockup's `.icon.s24` also wins over `.fill`), "bold" (wght 700, the checkbox check).
PLAIN = ("", 0, 20, 400)
FILLED = ("fill", 1, 20, 400)
SIZE24 = ("s24", 0, 24, 400)
BOLD = ("bold", 0, 20, 700)

ICONS = {
    "info": [PLAIN, FILLED],
    "error": [PLAIN, FILLED, SIZE24],
    "visibility": [SIZE24],
    "visibility_off": [SIZE24],
    "check": [PLAIN, BOLD],
    "chevron_right": [PLAIN],
    "phonelink_lock": [PLAIN],
    "schedule": [PLAIN, FILLED],
    "password": [PLAIN],
    "key": [PLAIN, SIZE24],
    "edit_note": [PLAIN],
    "devices": [PLAIN],
    "person_add": [PLAIN],
    "admin_panel_settings": [PLAIN, SIZE24],
    "public": [PLAIN],
    "computer": [PLAIN, SIZE24],
    "smartphone": [PLAIN],
    "tablet": [PLAIN],
    "content_copy": [PLAIN],
    "download": [PLAIN],
    "print": [PLAIN],
    "upload": [PLAIN],
    "timer": [FILLED],
    "logout": [FILLED],
    "inventory_2": [FILLED],
    "check_circle": [FILLED, SIZE24],
    "link_off": [SIZE24],
    "construction": [SIZE24],
    "timer_off": [SIZE24],
    "verified_user": [SIZE24],
    "waving_hand": [SIZE24],
    "search_off": [SIZE24],
    "hourglass_top": [SIZE24],
    "block": [SIZE24],
    "lock_reset": [SIZE24],
    "image": [PLAIN],
    # The join page's "You'll get" lines (JoinGet).
    "group": [PLAIN],
    "corporate_fare": [PLAIN],
    "workspaces": [PLAIN],
    # M9.7: the admin account's cards (the transition banner, "your own account").
    "switch_account": [FILLED],
    "person": [PLAIN],
    # M9.8: the OAuth consent pages (ui-oauth.md): the unverified tag and banner, the scope rows, the agent, a local tool.
    "warning": [PLAIN, FILLED],
    "edit": [SIZE24],
    "share": [SIZE24],
    "smart_toy": [PLAIN],
}


def ligature_map(font):
    """Icon name -> glyph name, through the font's ligature substitutions (aliases such as phonelink_lock)."""
    cmap = font.getBestCmap()
    by_first = {}
    for lookup in font["GSUB"].table.LookupList.Lookup:
        for subtable in lookup.SubTable:
            if subtable.LookupType == 7:
                subtable = subtable.ExtSubTable
            if getattr(subtable, "LookupType", None) != 4:
                continue
            for first, ligatures in subtable.ligatures.items():
                for ligature in ligatures:
                    by_first.setdefault(first, []).append((ligature.Component, ligature.LigGlyph))

    def resolve(name):
        glyphs = [cmap[ord(character)] for character in name]
        for components, target in by_first.get(glyphs[0], []):
            if list(components) == glyphs[1:]:
                return target
        return None

    return resolve


# The checked-in copy of the font (Material Symbols Rounded 2.971, Apache 2.0; tools/fonts/README.md).
DEFAULT_FONT = os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
                            "tools", "fonts", "MaterialSymbolsRounded[FILL,GRAD,opsz,wght].ttf")


def main():
    source = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_FONT
    base = TTFont(source)
    resolve = ligature_map(base)
    glyph_of = {name: resolve(name) or name for name in ICONS}
    locations = sorted({(fill, opsz, weight) for variants in ICONS.values() for (_, fill, opsz, weight) in variants})
    instances = {}
    for fill, opsz, weight in locations:
        instances[(fill, opsz, weight)] = instantiateVariableFont(TTFont(source), {"FILL": fill, "GRAD": 0, "opsz": opsz, "wght": weight})
    entries = []
    for name, variants in ICONS.items():
        for key, fill, opsz, weight in variants:
            font = instances[(fill, opsz, weight)]
            glyph_name = glyph_of[name] + (".fill" if fill and (glyph_of[name] + ".fill") in font.getGlyphOrder() else "")
            glyph_set = font.getGlyphSet()
            pen = SVGPathPen(glyph_set, ntos=lambda value: ("%.2f" % value).rstrip("0").rstrip("."))
            # Font units are y-up with the baseline at 0; Google's SVGs use viewBox 0 -960 960 960 with y down.
            glyph_set[glyph_name].draw(TransformPen(pen, (1, 0, 0, -1, 0, 0)))
            entries.append((name if not key else f"{name}.{key}", pen.getCommands()))
    lines = [
        "// GENERATED by server/scripts/generate-auth-icons.py from Material Symbols Rounded (the official variable font,",
        "// version 2.971); do not edit by hand. Material Symbols are Copyright Google LLC, Apache License 2.0",
        "// (https://github.com/google/material-design-icons).",
        "package io.hiki.server.accounts",
        "",
        "/**",
        " * The Material Symbols Rounded glyphs of the served sign-in pages (ui-login.md \"Delivery\": a self-hosted subset), as",
        " * SVG path data in Google's SVG coordinates (viewBox `0 -960 960 960`), instanced at the axes the approved mockup",
        " * renders. Keys: `name` (FILL 0, wght 400, opsz 20), `name.fill` (FILL 1), `name.s24` (opsz 24), `name.bold` (wght 700).",
        " */",
        "internal object AuthIcons {",
        "    val paths: Map<String, String> = mapOf(",
    ]
    for key, path in entries:
        lines.append(f'        "{key}" to "{path}",')
    lines += ["    )", "}", ""]
    output = "src/commonMain/kotlin/io/hiki/server/accounts/AuthIcons.kt"
    with open(output, "w") as handle:
        handle.write("\n".join(lines))
    print(f"wrote {len(entries)} glyphs to {output}")


if __name__ == "__main__":
    main()
