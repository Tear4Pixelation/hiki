# Fonts for code generation

`MaterialSymbolsRounded[FILL,GRAD,opsz,wght].ttf` is Google's Material Symbols Rounded variable font, version 2.971
(Apache License 2.0, https://github.com/google/material-design-icons). It is not shipped: the icon scripts read it to
generate vector paths for the glyphs the code uses.

- `python3 app/scripts/generate-font-symbols.py`, run from `hiki/`, regenerates the app's `FontSymbols.kt`.
- `python3 scripts/generate-auth-icons.py`, run from `hiki/server`, regenerates the served pages' icons.

Both default to this file; pass another path to use a different copy. They need fontTools.
