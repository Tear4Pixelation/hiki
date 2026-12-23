package io.hiki.core.publish

import io.hiki.core.markdown.CodeTokenKind

/**
 * `hiki-site.css` (docs/publish.md §5): the reader's stylesheet, built from [DesignTokens] (colour roles as
 * `--md-sys-color-*` for light and dark, the type scale as `--md-sys-typescale-*`, the layout numbers), with the app's
 * fonts. No layout depends on script; links to unpublished pages get their dotted underline and "Not published" tooltip
 * here (on hover and keyboard focus).
 */
object SiteStyles {
    /** [fontVersion] is the version in the served font file names (`/_hiki/fonts/inter-variable.<version>.ttf`). */
    fun css(fontVersion: String, mathFontHref: String? = null): String = buildString {
        append("@font-face{font-family:\"Inter\";src:url(/_hiki/fonts/inter-variable.").append(fontVersion)
            .append(".ttf) format(\"truetype\");font-weight:100 900;font-display:swap}\n")
        append("@font-face{font-family:\"JetBrains Mono\";src:url(/_hiki/fonts/jetbrains-mono-400.").append(fontVersion)
            .append(".ttf) format(\"truetype\");font-weight:400;font-display:swap}\n")
        // Latin Modern Math (GUST Font License): only fetched by pages that show <math>.
        append("@font-face{font-family:\"Latin Modern Math\";src:local(\"Latin Modern Math\"),local(\"LatinModernMath-Regular\")")
        if (mathFontHref != null) append(",url(").append(mathFontHref).append(") format(\"woff2\")")
        append(";font-display:swap}\n")
        append(":root{color-scheme:light dark;")
        colors(this, DesignTokens.light)
        typeScale(this)
        append("--hiki-content-width:").append(DesignTokens.Layout.CONTENT_WIDTH).append("px;")
        append("--hiki-side-padding:").append(DesignTokens.Layout.SIDE_PADDING).append("px;")
        append("--hiki-tree-width:").append(DesignTokens.Layout.TREE_WIDTH).append("px;")
        append("--hiki-tree-row:").append(DesignTokens.Layout.TREE_ROW_HEIGHT).append("px;")
        append("--hiki-tree-indent:").append(DesignTokens.Layout.TREE_INDENT).append("px;")
        append("--hiki-image-corner:").append(DesignTokens.Layout.IMAGE_CORNER).append("px}\n")
        append("@media (prefers-color-scheme:dark){:root{")
        colors(this, DesignTokens.dark)
        append("}}\n")
        for ((kind, role) in DesignTokens.codeTokenRoles) {
            append(".tok-").append(kind.name.lowercase()).append("{color:var(--md-sys-color-").append(role).append(")}")
        }
        append(".tok-").append(CodeTokenKind.Comment.name.lowercase()).append("{font-style:italic}\n")
        append(BASE)
    }

    private fun colors(out: StringBuilder, scheme: DesignTokens.ColorScheme) {
        for ((name, value) in scheme.roles()) out.append("--md-sys-color-").append(name).append(':').append(DesignTokens.hex(value)).append(';')
    }

    private fun typeScale(out: StringBuilder) {
        for (role in DesignTokens.typeRoles) {
            val prefix = "--md-sys-typescale-${role.name}"
            out.append(prefix).append("-size:").append(role.sizeSp).append("px;")
            out.append(prefix).append("-line-height:").append(role.lineHeightSp).append("px;")
            out.append(prefix).append("-weight:").append(role.weight).append(';')
            out.append(prefix).append("-tracking:").append(role.trackingSp).append("px;")
        }
    }

    private val BASE = """
*,*::before,*::after{box-sizing:border-box}
body{margin:0;background:var(--md-sys-color-surface);color:var(--md-sys-color-on-surface);font-family:Inter,system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;font-size:var(--md-sys-typescale-body-large-size);line-height:var(--md-sys-typescale-body-large-line-height);letter-spacing:var(--md-sys-typescale-body-large-tracking)}
a{color:var(--md-sys-color-primary)}
.skip-link{position:absolute;left:-9999px;top:8px}.skip-link:focus{left:8px;z-index:10;background:var(--md-sys-color-surface-container-highest);padding:8px 12px;border-radius:8px}
.visually-hidden{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0);clip-path:inset(50%);white-space:nowrap}
.site-header{display:flex;align-items:center;gap:16px;padding:12px var(--hiki-side-padding);border-bottom:1px solid var(--md-sys-color-outline-variant);flex-wrap:wrap}
.site-name{font-size:var(--md-sys-typescale-title-large-size);line-height:var(--md-sys-typescale-title-large-line-height);color:var(--md-sys-color-on-surface);text-decoration:none;font-weight:600}
.site-search{position:relative;margin-left:auto;display:flex;gap:8px}
.site-search input{font:inherit;font-size:var(--md-sys-typescale-body-medium-size);padding:8px 16px;border-radius:28px;border:none;background:var(--md-sys-color-surface-container-high);color:var(--md-sys-color-on-surface);min-width:220px}
.site-search button{font:inherit;font-size:var(--md-sys-typescale-label-large-size);font-weight:500;padding:8px 16px;border-radius:20px;border:none;background:var(--md-sys-color-secondary-container);color:var(--md-sys-color-on-secondary-container);cursor:pointer}
.search-results{position:absolute;top:100%;right:0;left:0;margin:4px 0 0;padding:4px 0;list-style:none;background:var(--md-sys-color-surface-container);border-radius:12px;box-shadow:0 2px 6px rgba(0,0,0,.2);z-index:5}
.search-results a{display:block;padding:8px 16px;text-decoration:none;color:var(--md-sys-color-on-surface)}
.site-version{font-size:var(--md-sys-typescale-label-medium-size);color:var(--md-sys-color-on-surface-variant)}
.site-versions{font-size:var(--md-sys-typescale-label-large-size)}.site-versions ul{list-style:none;margin:4px 0;padding:0}
.site-layout{display:flex;align-items:flex-start;gap:24px}
.site-tree{flex:0 0 var(--hiki-tree-width);padding:12px 12px 24px;position:sticky;top:0;max-height:100vh;overflow:auto}
.site-tree ul{list-style:none;margin:0;padding:0}.site-tree ul ul{padding-left:var(--hiki-tree-indent)}
.site-tree a{display:flex;align-items:center;min-height:var(--hiki-tree-row);padding:0 12px;border-radius:20px;color:var(--md-sys-color-on-surface-variant);text-decoration:none;font-size:var(--md-sys-typescale-label-large-size);font-weight:500}
.site-tree a[aria-current=page]{background:var(--md-sys-color-secondary-container);color:var(--md-sys-color-on-secondary-container)}
main{flex:1;min-width:0}
article{max-width:var(--hiki-content-width);padding:24px var(--hiki-side-padding) 64px}
h1{font-size:var(--md-sys-typescale-headline-large-size);line-height:var(--md-sys-typescale-headline-large-line-height);font-weight:600;margin:0 0 16px}
h2{font-size:var(--md-sys-typescale-headline-small-size);line-height:var(--md-sys-typescale-headline-small-line-height);font-weight:600;margin:1.4em 0 .4em}
h3{font-size:var(--md-sys-typescale-title-large-size);line-height:var(--md-sys-typescale-title-large-line-height);font-weight:600;margin:1.2em 0 .3em}
h4{font-size:var(--md-sys-typescale-title-medium-size);line-height:var(--md-sys-typescale-title-medium-line-height);font-weight:600;margin:1em 0 .2em}
p{margin:.5em 0}
.breadcrumbs ol{list-style:none;margin:0 0 8px;padding:0;display:flex;flex-wrap:wrap;gap:4px;font-size:var(--md-sys-typescale-label-large-size);color:var(--md-sys-color-on-surface-variant)}
.breadcrumbs li+li::before{content:"\203A";margin-right:4px}
.unpublished{text-decoration:underline dotted;text-underline-offset:3px;position:relative;cursor:help}
.unpublished:hover::after,.unpublished:focus-visible::after{content:attr(data-tip);position:absolute;left:0;top:100%;margin-top:4px;white-space:nowrap;background:var(--md-sys-color-inverse-surface);color:var(--md-sys-color-inverse-on-surface);font-size:var(--md-sys-typescale-body-medium-size);padding:4px 8px;border-radius:4px;z-index:5}
dl.properties{display:grid;grid-template-columns:max-content 1fr;gap:4px 24px;margin:0 0 24px;font-size:var(--md-sys-typescale-body-medium-size)}
dl.properties dt{color:var(--md-sys-color-on-surface-variant)}dl.properties dd{margin:0}dl.properties dl{display:grid;grid-template-columns:max-content 1fr;gap:2px 16px;margin:0}
ul,ol{margin:.3em 0;padding-left:1.6em}ul.tasks{list-style:none}li.task>input{margin:0 .5em 0 -1.4em}
blockquote{margin:.6em 0;padding:2px 16px;border-left:3px solid var(--md-sys-color-outline)}
.callout{--callout:#0969da;margin:.8em 0;padding:8px 16px;border-left:4px solid var(--callout);border-radius:4px;background:color-mix(in srgb,var(--callout) 8%,transparent)}
.callout-title{font-weight:600;color:var(--callout)}summary.callout-title{cursor:pointer}
.callout-tip{--callout:#1a7f37}.callout-important{--callout:#8250df}.callout-warning{--callout:#9a6700}.callout-caution{--callout:#cf222e}
code{font-family:"JetBrains Mono",ui-monospace,Menlo,Consolas,monospace;font-size:.88em;background:var(--md-sys-color-surface-container-high);padding:.1em .3em;border-radius:4px}
pre{position:relative;background:var(--md-sys-color-surface-container);padding:12px 16px;border-radius:12px;overflow-x:auto}pre code{background:none;padding:0;font-size:.85em}
pre .copy{position:absolute;top:8px;right:8px;font:inherit;font-size:12px;border:none;border-radius:12px;padding:2px 10px;background:var(--md-sys-color-secondary-container);color:var(--md-sys-color-on-secondary-container);cursor:pointer}
hr{border:none;border-top:1px solid var(--md-sys-color-outline-variant);margin:1.5em 0}
div.table{overflow-x:auto;margin:.8em 0}table{border-collapse:collapse;font-size:var(--md-sys-typescale-body-medium-size)}
th,td{border:1px solid var(--md-sys-color-outline-variant);padding:6px 10px;vertical-align:top;text-align:left}th{background:var(--md-sys-color-surface-container);font-weight:600}
.align-center{text-align:center}.align-end{text-align:right}
figure{margin:1em 0}figure.database figcaption{font-weight:600}.as-of{margin:2px 0 4px;color:var(--md-sys-color-on-surface-variant);font-size:var(--md-sys-typescale-body-medium-size)}
p.note{color:var(--md-sys-color-on-surface-variant);font-style:italic}
figure.image img{max-width:100%;height:auto;border-radius:var(--hiki-image-corner)}figure.image figcaption{color:var(--md-sys-color-on-surface-variant);font-size:var(--md-sys-typescale-body-medium-size);margin-top:4px}
math{font-family:"Latin Modern Math","STIX Two Math",math}math[display=block]{margin:.8em 0;overflow-x:auto;overflow-y:hidden}
mtd.left{text-align:left;text-align:-webkit-left}mtd.right{text-align:right;text-align:-webkit-right}
mtable.lines>mtr>mtd{padding:.35em 0}mtable.lines>mtr:first-child>mtd{padding-top:0}mtable.lines>mtr:last-child>mtd{padding-bottom:0}
.math-block{margin:.8em 0}img.math{vertical-align:middle}img.math-display{display:block;margin:.8em auto}.boxed{border:1px solid;padding:.2em}
@media (prefers-color-scheme:dark){img.math{filter:invert(1)}}
.site-index{padding-left:1.2em}
.site-footer{padding:24px var(--hiki-side-padding);color:var(--md-sys-color-on-surface-variant);font-size:var(--md-sys-typescale-body-medium-size);border-top:1px solid var(--md-sys-color-outline-variant)}
.status-page{max-width:var(--hiki-content-width);padding:48px var(--hiki-side-padding)}
.search-page ol{padding-left:1.2em}.search-page li{margin:12px 0}.search-page .snippet{display:block;color:var(--md-sys-color-on-surface-variant);font-size:var(--md-sys-typescale-body-medium-size)}
@media (max-width:880px){:root{--hiki-side-padding:16px}.site-layout{flex-direction:column;align-items:stretch}.site-tree{order:1;flex:none;position:static;max-height:none;border-top:1px solid var(--md-sys-color-outline-variant)}.site-search input{min-width:0;width:100%}}
@media print{.site-tree,.site-search,.skip-link{display:none}}
""".trim() + "\n"
}
