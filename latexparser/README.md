# latexparser (vendored)

Unmodified sources of `io.github.huarangmeng:latex-parser` 1.7.5 and `latex-base` 1.7.5
(<https://github.com/huarangmeng/latex>, MIT, see `LICENSE`), taken from the Maven Central `-sources.jar`s.

The only change: the packages `com.hrm.latex.*` are renamed to `io.hiki.latex.*`, so this copy can sit next to the
published parser the app's renderer uses. It exists because upstream publishes no `linuxX64`/`mingwX64` artifact and
the native server converts LaTeX to MathML for published pages (docs/publish.md §4.2). To update: replace the
sources with a newer release and rerun the package rename (`sed 's/com\.hrm\.latex\./io.hiki.latex./g'`).
