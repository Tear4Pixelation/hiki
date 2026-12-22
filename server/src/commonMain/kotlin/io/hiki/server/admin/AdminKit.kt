package io.hiki.server.admin

import io.hiki.server.accounts.Html
import io.hiki.server.accounts.HtmlBuilder
import io.hiki.server.accounts.classes
import io.hiki.server.accounts.html

/**
 * The components of the admin pages (ui-admin.md; the approved reference `Protiki/admin/admin.html`, whose builders these
 * mirror one to one: `head`, `section`, `row`, `list`, `sw`, `settingRow`, `avatar`, `iconLead`, `reachBar`, `dialog`,
 * the menus). Everything goes through [HtmlBuilder], so every text and attribute is escaped; there is no inline style
 * or script anywhere (the CSP allows neither).
 *
 * The server renders the pages; the one script ([AdminAssets.script]) only enhances them. So every action is a form:
 * a switch is the submit button of its own small form, a menu is a `<details>` whose items are forms or links, and a
 * dialog is a page state (`?dialog=…`, rendered open over the page, "Cancel" links back) that the script fetches and
 * shows in place instead.
 */
internal object AdminKit {
    /** A Material Symbols glyph as inline SVG in the 1 em `.icon` box (`""`, `"fill"` or `"s24"` variant, as in the mockup). */
    fun HtmlBuilder.icon(name: String, extraClass: String? = null, variant: String = if (extraClass?.split(' ')?.contains("s24") == true) "s24" else "") {
        val key = if (variant.isEmpty()) name else "$name.$variant"
        val path = requireNotNull(AdminIcons.paths[key]) { "no admin icon $key; add it to generate-admin-icons.py" }
        element("span", "class" to classes("icon", extraClass), "aria-hidden" to "true") {
            append(Html.trusted("""<svg viewBox="0 -960 960 960" focusable="false"><path d="$path"/></svg>"""))
        }
    }

    fun iconHtml(name: String, extraClass: String? = null): Html = html { icon(name, extraClass) }

    /** "JD" from "Jan Doe": the first letters of up to two words (the mockup's `initials`). */
    fun initials(name: String): String =
        name.split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "?" }

    // ---- Page structure ----

    /** A link that is also a crumb/back target, or a dialog opener. */
    class Crumb(val href: String, val label: String)

    /**
     * The page header (`head` in the mockup): the narrow layout's back arrow (a link: to the list, or to [back]), the
     * breadcrumb, the 32/40 title, the subtitle and the trailing actions.
     */
    fun HtmlBuilder.pageHead(title: String, sub: Html? = null, actions: Html? = null, crumb: Crumb? = null, back: String = "/admin") {
        element("div", "class" to "page-head") {
            element("a", "class" to "ibtn back-mobile state", "href" to back, "title" to "Back", "aria-label" to "Back") { icon("arrow_back", "s24") }
            element("div", "class" to "titles") {
                if (crumb != null) {
                    element("div", "class" to "crumb") {
                        element("a", "href" to crumb.href) { text(crumb.label) }
                        icon("chevron_right", "s18")
                    }
                }
                element("h1", "class" to "page-title") { text(title) }
                if (sub != null) element("p", "class" to "page-sub") { append(sub) }
            }
            element("div", "class" to "page-actions") { if (actions != null) append(actions) }
        }
    }

    fun HtmlBuilder.section(title: String, note: String? = null, action: Html? = null, id: String? = null, body: HtmlBuilder.() -> Unit) {
        element("section", "class" to "section", "id" to id) {
            element("div", "class" to "section-head") {
                element("h2", "class" to "section-title") { text(title) }
                if (note != null) element("span", "class" to "section-note") { text(note) }
                if (action != null) append(action)
            }
            body()
        }
    }

    /**
     * One connected-list row (`row` in the mockup). [href] makes the whole row a link (focusable, Enter activates it);
     * [filterText] lets the script's live filter match it. [trailingActions] of two or more marks the row `acts2`: on a
     * narrow list its buttons wrap below the text, end-aligned (ui-admin-merged.md "Common rules").
     */
    fun HtmlBuilder.row(
        headline: Html,
        support: Html? = null,
        lead: Html? = null,
        trail: Html? = null,
        tall: Boolean = false,
        href: String? = null,
        filterText: String? = null,
        supportClass: String? = null,
        trailingActions: Int = 0,
    ) {
        val wrap = if (trailingActions >= 2) "acts2" else null
        val content: HtmlBuilder.() -> Unit = {
            if (lead != null) append(lead)
            element("div", "class" to "body") {
                element("div", "class" to "headline") { append(headline) }
                if (support != null) element("div", "class" to classes("support", supportClass)) { append(support) }
            }
            if (trail != null) element("div", "class" to "trail") { append(trail) }
        }
        if (href != null) {
            element("li", "class" to "rowwrap", "data-filter-text" to filterText) {
                element("a", "class" to classes("citem", "click", "state", if (tall) "tall" else null, wrap), "href" to href, body = content)
            }
        } else {
            element("li", "class" to classes("citem", if (tall) "tall" else null, wrap), "data-filter-text" to filterText, body = content)
        }
    }

    fun HtmlBuilder.list(rows: HtmlBuilder.() -> Unit) {
        element("ul", "class" to "clist", body = rows)
    }

    fun HtmlBuilder.empty(message: String) {
        element("div", "class" to "empty") { text(message) }
    }

    fun HtmlBuilder.hint(message: String) {
        element("p", "class" to "hint") { text(message) }
    }

    fun txt(value: String, extraClass: String? = null): Html = html { element("span", "class" to classes("txt", extraClass)) { text(value) } }

    fun plain(value: String): Html = html { text(value) }

    fun avatar(name: String, variant: String? = null): Html = html { element("div", "class" to classes("lead", variant)) { text(initials(name)) } }

    fun iconLead(name: String, variant: String = "n"): Html = html { element("div", "class" to "lead $variant") { icon(name, "s24") } }

    /** A tag (24 dp, 8 dp corners): [tone] `p`, `t`, `e`, `w`, `ok` or null (neutral). */
    fun tag(label: String, tone: String? = null, iconName: String? = null): Html = html {
        element("span", "class" to classes("tag", tone)) {
            if (iconName != null) icon(iconName)
            text(label)
        }
    }

    fun HtmlBuilder.chevron() = icon("chevron_right")

    // ---- Forms and controls ----

    /** The hidden CSRF field (A31: a per-session synchronizer token in every form). */
    fun HtmlBuilder.csrf(token: String) = void("input", "type" to "hidden", "name" to "csrf", "value" to token)

    fun HtmlBuilder.hidden(name: String, value: String) = void("input", "type" to "hidden", "name" to name, "value" to value)

    /**
     * A POST form around [body] (`display:contents`, so it doesn't change the layout of the row it sits in) with the CSRF
     * token and [fields].
     */
    fun HtmlBuilder.postForm(action: String, token: String, fields: Map<String, String> = emptyMap(), multipart: Boolean = false, id: String? = null, body: HtmlBuilder.() -> Unit) {
        element(
            "form", "method" to "post", "action" to action, "class" to "inline", "id" to id,
            "enctype" to if (multipart) "multipart/form-data" else null,
        ) {
            csrf(token)
            for ((name, value) in fields) hidden(name, value)
            body()
        }
    }

    /**
     * A switch (M3, `role="switch"`) that posts `key`=[key], `value`=the new state to [action]. Without the script this is
     * a plain submit; the script flips it at once while the post runs.
     */
    fun switchForm(action: String, token: String, key: String, on: Boolean, disabled: Boolean = false, label: String): Html = html {
        postForm(action, token, mapOf("key" to key, "value" to (!on).toString())) {
            element(
                "button", "type" to "submit", "class" to "switch", "role" to "switch", "aria-checked" to on.toString(),
                "aria-label" to label, "disabled" to disabled, "data-switch" to true,
            ) { icon("check") }
        }
    }

    /** A connected button group: each option posts `key`=[key], `value`=its value. */
    fun buttonGroup(action: String, token: String, key: String, options: List<Pair<String, String>>, selected: String?, disabled: Boolean = false): Html = html {
        postForm(action, token, mapOf("key" to key)) {
            element("div", "class" to "bgroup", "role" to "group") {
                for ((value, label) in options) {
                    element(
                        "button", "type" to "submit", "name" to "value", "value" to value, "aria-pressed" to (value == selected).toString(),
                        "disabled" to disabled,
                    ) { text(label) }
                }
            }
        }
    }

    /** A button styled `.btn` posting [action] (with [fields]). */
    fun actionButton(action: String, token: String, label: String, style: String, fields: Map<String, String> = emptyMap(), iconName: String? = null, disabled: Boolean = false, extraClass: String? = null): Html = html {
        postForm(action, token, fields) {
            element("button", "type" to "submit", "class" to classes("btn", style, if (iconName != null) "icon-lead" else null, extraClass), "disabled" to disabled) {
                if (iconName != null) icon(iconName)
                text(label)
            }
        }
    }

    /** A link styled `.btn`; [dialog] marks it as a dialog opener for the script (it fetches and shows the dialog in place). */
    fun linkButton(href: String, label: String, style: String, iconName: String? = null, dialog: Boolean = false, disabled: Boolean = false, extraClass: String? = null, title: String? = null): Html = html {
        element(
            "a", "class" to classes("btn", style, if (iconName != null) "icon-lead" else null, extraClass), "href" to if (disabled) null else href,
            "data-dialog" to dialog, "aria-disabled" to if (disabled) "true" else null, "role" to "button", "title" to title,
        ) {
            if (iconName != null) icon(iconName)
            text(label)
        }
    }

    /** A filter chip (a link to the filtered page). */
    fun HtmlBuilder.chip(label: String, href: String, selected: Boolean) {
        element("a", "class" to "chip", "href" to href, "aria-pressed" to selected.toString()) {
            if (selected) icon("check")
            text(label)
        }
    }

    // ---- Tiles, bars ----

    /** A whole percentage in 0..100 for the `.pN` width classes (no inline styles under the CSP). */
    fun percent(part: Double, whole: Double): Int = if (whole <= 0.0) 0 else ((part / whole) * 100).toInt().coerceIn(0, 100)

    fun HtmlBuilder.bar(percentage: Int, extraClass: String? = null) {
        element("div", "class" to classes("bar", extraClass)) { element("i", "class" to "p${percentage.coerceIn(0, 100)}") }
    }

    fun HtmlBuilder.tile(label: String, value: String, iconName: String? = null, barPercent: Int? = null, support: Html? = null) {
        element("div", "class" to "tile") {
            element("div", "class" to "tl") {
                if (iconName != null) icon(iconName, "s18")
                text(label)
            }
            element("div", "class" to "tv") { text(value) }
            if (barPercent != null) bar(barPercent)
            if (support != null) element("div", "class" to "ts") { append(support) }
        }
    }

    /** The reach bar (Full / Edit / View), widths as whole percentages. */
    fun reachBar(full: Int, edit: Int, view: Int): Html = html {
        val total = (full + edit + view).coerceAtLeast(1).toDouble()
        element("div", "class" to "reach", "title" to "$full full · $edit edit · $view view") {
            element("i", "class" to "full p${percent(full.toDouble(), total)}")
            element("i", "class" to "edit p${percent(edit.toDouble(), total)}")
            element("i", "class" to "view p${percent(view.toDouble(), total)}")
        }
    }

    fun HtmlBuilder.legend() {
        element("div", "class" to "legend") {
            element("span", "class" to "full") { text("Full") }
            element("span", "class" to "edit") { text("Edit") }
            element("span", "class" to "view") { text("View") }
        }
    }

    // ---- Menus ----

    /** One menu item: a link, or a POST form button. */
    class MenuItem(
        val label: String,
        val iconName: String? = null,
        val sub: String? = null,
        val href: String? = null,
        val dialog: Boolean = false,
        val post: String? = null,
        val fields: Map<String, String> = emptyMap(),
        val danger: Boolean = false,
        val checked: Boolean? = null,
    )

    /**
     * The vibrant M3 Expressive vertical menu (ui-sidebar.md "Menus") behind [summary]: a `<details>` that opens in place
     * without the script; the script positions it like the app's `HikiMenu`, closes it on Escape and outside clicks.
     */
    fun HtmlBuilder.menu(token: String, summary: Html, summaryClass: String, label: String, groups: List<List<MenuItem>>, anchorClass: String? = null) {
        element("details", "class" to classes("menu-anchor", anchorClass), "data-menu" to true) {
            element("summary", "class" to summaryClass, "aria-haspopup" to "menu", "title" to label, "aria-label" to label) { append(summary) }
            element("div", "class" to "menu", "role" to "menu") {
                for (group in groups) {
                    element("div", "class" to "mgroup") {
                        for (item in group) menuItem(token, item)
                    }
                }
            }
        }
    }

    private fun HtmlBuilder.menuItem(token: String, item: MenuItem) {
        val role = if (item.checked != null) "menuitemradio" else "menuitem"
        val content: HtmlBuilder.() -> Unit = {
            if (item.iconName != null) icon(item.iconName)
            element("span", "class" to "mtext") {
                text(item.label)
                if (item.sub != null) element("span", "class" to "msub") { text(item.sub) }
            }
            if (item.checked == true) icon("check")
        }
        val itemClass = classes("state", if (item.danger) "danger" else null)
        if (item.post != null) {
            element("form", "method" to "post", "action" to item.post) {
                csrf(token)
                for ((name, value) in item.fields) hidden(name, value)
                element("button", "type" to "submit", "role" to role, "class" to itemClass, "aria-checked" to item.checked?.toString(), body = content)
            }
        } else {
            element("a", "href" to item.href, "role" to role, "class" to itemClass, "data-dialog" to item.dialog, "aria-checked" to item.checked?.toString(), body = content)
        }
    }

    // ---- Dialogs ----

    /**
     * A dialog (`dialog` in the mockup): a scrim over the page with the dialog card. [closeHref] is where Cancel and a
     * click on the scrim go (the page without the dialog); the script closes it in place instead. The confirming action
     * is a FilledTonal button (destructive: `errorContainer`), the others are Text buttons (the app's rule).
     */
    fun HtmlBuilder.dialog(
        title: String,
        closeHref: String,
        iconName: String? = null,
        body: Html? = null,
        wide: Boolean = false,
        content: HtmlBuilder.() -> Unit,
    ) {
        element("div", "class" to "scrim", "data-scrim" to true) {
            element("a", "class" to "scrim-close", "href" to closeHref, "aria-label" to "Close", "tabindex" to "-1", "data-close" to true)
            element(
                "div", "class" to classes("dialog", if (iconName != null) "center" else null, if (wide) "wide" else null),
                "role" to "dialog", "aria-modal" to "true", "aria-labelledby" to "dialog-title",
            ) {
                if (iconName != null) element("div", "class" to "dicon") { icon(iconName, "s24") }
                element("h2", "id" to "dialog-title") { text(title) }
                if (body != null) element("p") { append(body) }
                content()
            }
        }
    }

    /** The dialog's action row: an optional Cancel link back to [closeHref], then [confirm]. */
    fun HtmlBuilder.dialogActions(closeHref: String?, cancelLabel: String = "Cancel", confirm: HtmlBuilder.() -> Unit) {
        element("div", "class" to "actions") {
            if (closeHref != null) element("a", "class" to "btn text", "href" to closeHref, "data-close" to true, "role" to "button") { text(cancelLabel) }
            confirm()
        }
    }

    fun HtmlBuilder.submit(label: String, danger: Boolean = false, name: String? = null, value: String? = null) {
        element("button", "type" to "submit", "class" to if (danger) "btn danger" else "btn tonal", "name" to name, "value" to value, "data-ok" to true) { text(label) }
    }

    /** An outlined text field (the mockup's `.field`). */
    fun HtmlBuilder.field(
        label: String,
        name: String,
        value: String? = null,
        type: String = "text",
        placeholder: String? = null,
        help: String? = null,
        error: String? = null,
        autocomplete: String = "off",
        inputMode: String? = null,
        maxLength: Int? = null,
        required: Boolean = false,
        autofocus: Boolean = false,
    ) {
        val id = "f-$name"
        element("div", "class" to classes("field", if (error != null) "invalid" else null)) {
            element("label", "for" to id) { text(label) }
            void(
                "input", "id" to id, "name" to name, "type" to type, "value" to value, "placeholder" to placeholder, "autocomplete" to autocomplete,
                "inputmode" to inputMode, "maxlength" to maxLength, "required" to required, "autofocus" to autofocus,
                "aria-invalid" to if (error != null) "true" else null,
            )
            if (error != null) element("div", "class" to "err") { text(error) } else if (help != null) element("div", "class" to "help") { text(help) }
        }
    }

    fun HtmlBuilder.selectField(label: String, name: String, options: List<Pair<String, String>>, selected: String?, help: String? = null, extraClass: String? = null) {
        val id = "f-$name"
        element("div", "class" to classes("field", extraClass)) {
            element("label", "for" to id) { text(label) }
            element("select", "id" to id, "name" to name) {
                for ((value, optionLabel) in options) element("option", "value" to value, "selected" to (value == selected)) { text(optionLabel) }
            }
            if (help != null) element("div", "class" to "help") { text(help) }
        }
    }

    /** A radio or checkbox row with a supporting line (`.radio` in the mockup). */
    fun HtmlBuilder.choice(type: String, name: String, value: String, label: String, sub: String?, checked: Boolean, disabled: Boolean = false) {
        element("label", "class" to "radio", "aria-disabled" to if (disabled) "true" else null) {
            void("input", "type" to type, "name" to name, "value" to value, "checked" to checked, "disabled" to disabled)
            element("span") {
                text(label)
                if (sub != null) element("small") { text(sub) }
            }
        }
    }

    /** A link shown once, in a copy row (the copy button needs the script; without it the text is selectable). */
    fun HtmlBuilder.copyRow(value: String) {
        element("div", "class" to "copyrow") {
            element("span", "class" to "mono", "data-copy-source" to true) { text(value) }
            element("button", "type" to "button", "class" to "btn text", "data-copy" to true, "hidden" to true) { text("Copy") }
        }
    }
}
