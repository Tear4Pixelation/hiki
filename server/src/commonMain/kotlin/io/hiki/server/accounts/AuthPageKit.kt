package io.hiki.server.accounts

/**
 * The components of the served identity pages (ui-login.md; the approved reference `Protiki/login/login.js`, whose
 * builders these mirror one to one: `page`, `textField`, `fields`, `row`, `banner`, `actions`, …). All markup goes
 * through [HtmlBuilder], so every text and attribute is escaped.
 */
internal object AuthKit {
    /** How an icon is drawn (the mockup's classes, as they resolve in its CSS: `.s24` wins over `.fill`). */
    enum class IconStyle(val glyphSuffix: String, val sizeClass: String?) {
        Plain("", null),
        Filled(".fill", null),
        Size24(".s24", "s24"),
        Small("", "s18"),
        SmallFilled(".fill", "s18"),
        Bold(".bold", null),
    }

    /** A Material Symbols glyph as inline SVG in the 1 em `.icon` box. */
    fun HtmlBuilder.icon(name: String, style: IconStyle = IconStyle.Plain, extraClass: String? = null, attributes: Array<Pair<String, Any?>> = emptyArray()) {
        val path = requireNotNull(AuthIcons.paths[name + style.glyphSuffix]) { "no icon $name${style.glyphSuffix}; add it to generate-auth-icons.py" }
        element("span", "class" to classes("icon", style.sizeClass, extraClass), "aria-hidden" to "true", *attributes) {
            append(Html.trusted("""<svg viewBox="0 -960 960 960" focusable="false"><path d="$path"/></svg>"""))
        }
    }

    // ---- Server identity ----

    /** The server identity of a page: the overline ("Signing in to"), name, host and avatar (image or initials). */
    class Identity(val overline: String, val name: String, val host: String, val imageUrl: String?)

    /** "HH" for "Hiki at home": the first letters of up to two words, skipping at, the, of, and. */
    fun initials(name: String): String {
        val words = name.split(Regex("\\s+")).filter { it.isNotEmpty() && it.lowercase() !in setOf("at", "the", "of", "and") }
        return words.take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "H" }
    }

    fun HtmlBuilder.serverAvatar(identity: Identity, extraClass: String? = null) {
        if (identity.imageUrl != null) {
            element("div", "class" to classes("av", "img", extraClass)) { void("img", "src" to identity.imageUrl, "alt" to "") }
        } else {
            element("div", "class" to classes("av", extraClass)) { text(initials(identity.name)) }
        }
    }

    fun HtmlBuilder.identityBlock(identity: Identity) {
        element("div", "class" to "ident") {
            serverAvatar(identity)
            element("div", "class" to "txt") {
                element("div", "class" to "over") { text(identity.overline) }
                element("div", "class" to "nm") { text(identity.name) }
                element("div", "class" to "host") { text(identity.host) }
            }
        }
    }

    // ---- Fields ----

    /** A trailing info icon with an M3 plain tooltip (CSS only). */
    fun info(text: String): Html = html {
        element("span", "class" to "tip") {
            element("button", "type" to "button", "class" to "ibtn state", "aria-label" to text) { icon("info") }
            element("span", "class" to "tt", "role" to "tooltip") { text(text) }
        }
    }

    /** The eye button (script only: hidden without it, ui-login.md "Script"). */
    fun eye(fieldId: String): Html = html {
        element("button", "type" to "button", "class" to "ibtn state", "data-eye" to fieldId, "aria-label" to "Show password", "hidden" to true, "data-js-only" to true) {
            icon("visibility", IconStyle.Size24, attributes = arrayOf("data-glyph" to "show"))
            icon("visibility_off", IconStyle.Size24, attributes = arrayOf("data-glyph" to "hide", "hidden" to true))
        }
    }

    /**
     * An M3 filled text field shaped as a segment (ui-login.md "The field"). No supporting text: only an [error] line,
     * inside the segment. [placeholder] shows only while focused and empty (CSS).
     */
    fun textField(
        name: String?,
        label: String,
        id: String = "f_${name ?: label.lowercase().replace(' ', '_')}",
        type: String = "text",
        value: String? = null,
        error: String? = null,
        autocomplete: String = "off",
        trailing: Html? = null,
        readonly: Boolean = false,
        code: Boolean = false,
        placeholder: String = " ",
        attributes: List<Pair<String, Any?>> = emptyList(),
    ): Html = html {
        element("div", "class" to classes("sf", if (error != null) "err" else null, if (trailing != null || error != null) "trailing" else null, if (readonly) "ro" else null, if (code) "code" else null)) {
            void(
                "input", "id" to id, "name" to name, "type" to type, "value" to value, "placeholder" to placeholder, "autocomplete" to autocomplete,
                "readonly" to readonly, "aria-invalid" to (error != null).takeIf { it }?.toString(), *attributes.toTypedArray(),
            )
            element("label", "for" to id) { text(label) }
            if (trailing != null) {
                element("span", "class" to "tr") { append(trailing) }
            } else if (error != null) {
                element("span", "class" to "tr erricon") { icon("error", IconStyle.Size24) }
            }
            if (error != null) element("div", "class" to "sup") { text(error) }
        }
    }

    fun passwordField(label: String = "Password", name: String = "password", id: String = "f_$name", autocomplete: String = "current-password", error: String? = null, required: Boolean = true): Html =
        textField(name, label, id = id, type = "password", autocomplete = autocomplete, trailing = eye(id), error = error, attributes = listOf("required" to required))

    /** A connected group: optional header and one intro line, then the fields or rows, then [after] (notes). */
    fun group(header: String? = null, intro: String? = null, items: List<Html>, after: Html = Html.EMPTY, extraAttributes: Array<Pair<String, Any?>> = emptyArray()): Html = html {
        element("section", "class" to "fgroup", *extraAttributes) {
            if (header != null) element("h2", "class" to "ghead") { text(header) }
            if (intro != null) element("p", "class" to "gintro") { text(intro) }
            element("div", "class" to "clist") { items.forEach(::append) }
            append(after)
        }
    }

    /** The new-password group's intro: the minimum ([PasswordPolicy.minLengthFor]) the server enforces for this account. */
    fun passwordRule(minLength: Int): String = "At least $minLength characters. A few random words work well."
    const val USERNAME_RULE = "3–32 characters: a–z, 0–9, dot, dash, underscore"

    /** New password and its repeat (always both, decision 2). Fields `password`, `confirm` (the contract). */
    fun newPassword(username: String?, minLength: Int, error: String? = null, repeatError: String? = null, header: String = "Password", intro: String = passwordRule(minLength), label: String = "Password"): Html {
        val password = textField(
            "password", label, id = "f_newpw", type = "password", autocomplete = "new-password", trailing = eye("f_newpw"), error = error,
            attributes = listOf("minlength" to minLength.toString(), "maxlength" to "256", "required" to true, "data-strength" to true, "data-user" to username),
        )
        val repeat = textField(
            "confirm", "Repeat password", id = "f_repeat", type = "password", autocomplete = "new-password", trailing = eye("f_repeat"), error = repeatError,
            attributes = listOf("required" to true, "data-repeat" to true),
        )
        val status = html {
            element("div", "class" to "gnote pwstatus", "id" to "pwstatus", "hidden" to true) {
                element("div", "class" to "lpi") {
                    element("div", "class" to "a")
                    element("div", "class" to "t")
                }
                element("span", "id" to "pwhint")
            }
        }
        return group(header, intro, listOf(password, repeat), after = status)
    }

    /** Display name and username (setup, invite, sign-up); [fixedUsername] is read-only with [fixedBy]'s info. */
    fun accountFields(displayName: String?, username: String?, errors: Map<String, String>, fixedUsername: String? = null, fixedBy: String? = null): Html {
        val usernameField = if (fixedUsername != null) {
            textField(null, "Username", id = "f_username", value = fixedUsername, readonly = true, autocomplete = "username", trailing = fixedBy?.let(::info))
        } else {
            val error = errors["username"]
            textField(
                "username", "Username", id = "f_username", autocomplete = "username", value = username, error = error,
                trailing = if (error == null) info(USERNAME_RULE) else null,
                attributes = listOf("autocapitalize" to "none", "spellcheck" to "false", "required" to true),
            )
        }
        val nameField = textField("displayName", "Display name", id = "f_name", autocomplete = "name", value = displayName, error = errors["displayName"], attributes = listOf("required" to true))
        return group("Your account", "Others type your username to share pages with you.", listOf(nameField, usernameField))
    }

    // ---- Rows ----

    /** The leading element of a row: an icon in a tonal circle ([tonal]) or a bare 24 dp icon. */
    fun leadIcon(name: String, tonal: Boolean = true): Html = html {
        element("span", "class" to if (tonal) "lead s" else "lead n") { icon(name, if (tonal) IconStyle.Plain else IconStyle.Size24) }
    }

    /**
     * A connected-list row. [href] makes it a link, [postForm] a submit button of that (hidden) form; otherwise it is a
     * plain row. [trail] is the trailing content.
     */
    fun row(
        lead: Html?,
        headline: Html,
        support: Html? = null,
        trail: Html? = null,
        href: String? = null,
        postForm: String? = null,
        tall: Boolean = false,
        direction: String? = null,
    ): Html = html {
        val clickable = href != null || postForm != null
        val rowClass = classes("citem", if (tall) "tall" else null, if (clickable) "click state" else null)
        val content: HtmlBuilder.() -> Unit = {
            if (lead != null) append(lead)
            element("div", "class" to "body") {
                element("div", "class" to "headline") { append(headline) }
                if (support != null) element("div", "class" to "support") { append(support) }
            }
            if (trail != null) element("div", "class" to "trail") { append(trail) }
        }
        when {
            href != null -> element("a", "class" to rowClass, "href" to href, "data-dir" to direction, body = content)
            postForm != null -> element("button", "type" to "submit", "form" to postForm, "class" to rowClass, "data-dir" to direction, body = content)
            else -> element("div", "class" to rowClass, body = content)
        }
    }

    fun textOf(value: String): Html = html { text(value) }

    /** The account a step is about, as a one-item group (its avatar on the common edge). */
    fun accountGroup(displayName: String, username: String, action: Html? = null, header: String? = null): Html {
        val lead = html { element("span", "class" to "lead") { text(displayName.firstOrNull()?.uppercase() ?: "?") } }
        return group(header, items = listOf(row(lead, textOf(displayName), textOf("@$username"), trail = action)))
    }

    /** An M3 switch row (native checkbox; the check icon centred in the handle). */
    fun switchRow(name: String, headline: String, support: String, checked: Boolean): Html = html {
        element("label", "class" to "citem tall state") {
            element("div", "class" to "body") {
                element("div", "class" to "headline") { text(headline) }
                element("div", "class" to "support") { text(support) }
            }
            element("span", "class" to "swwrap") {
                void("input", "type" to "checkbox", "role" to "switch", "name" to name, "value" to "true", "checked" to checked)
                element("span", "class" to "switch", "aria-hidden" to "true") { icon("check") }
            }
        }
    }

    // ---- Banners, status, actions ----

    enum class BannerKind(val cssClass: String?) { Warning(null), Info("info"), Error("err"), Ok("ok") }

    /** A banner: 16 dp corners; errors in errorContainer (decision 11). [first]: at the top of a form (no gap above). */
    fun banner(kind: BannerKind, iconName: String, first: Boolean = false, keepGap: Boolean = false, body: HtmlBuilder.() -> Unit): Html = html {
        element(
            "div", "class" to classes("banner", kind.cssClass, if (first) "first" else null, if (keepGap) "keep-gap" else null),
            "role" to if (kind == BannerKind.Error || kind == BannerKind.Warning) "alert" else "status",
        ) {
            icon(iconName, IconStyle.Filled)
            element("div", "class" to "body", body = body)
        }
    }

    enum class Tone(val cssClass: String?) { Neutral(null), Ok("ok"), Error("e") }

    /** The 56 dp status icon tile of status pages. */
    fun statusIcon(name: String, tone: Tone = Tone.Neutral): Html = html {
        element("div", "class" to classes("bigicon", tone.cssClass)) { icon(name, IconStyle.Size24) }
    }

    /** Labels that go back (the step slides the other way, ui-login.md "Motion"). */
    private val BACKWARD_LABELS = setOf("Back", "Cancel", "Change", "Sign in instead", "Use another account", "Use the authenticator app instead", "Later")

    enum class ButtonKind(val cssClass: String) { Filled("filled"), Tonal("tonal"), Outlined("outlined"), Text("text"), Danger("danger") }

    /** A button: `submit` posts the step's form (or [form]); `name`/`value` say which action. */
    fun button(
        label: String,
        kind: ButtonKind = ButtonKind.Filled,
        type: String = "submit",
        name: String? = null,
        value: String? = null,
        form: String? = null,
        iconName: String? = null,
        extraClass: String? = null,
        disabled: Boolean = false,
        noValidate: Boolean = false,
        attributes: List<Pair<String, Any?>> = emptyList(),
    ): Html = html {
        element(
            "button", "type" to type, "class" to classes("btn", kind.cssClass, if (iconName != null) "icon-lead" else null, "state", extraClass),
            "name" to name, "value" to value, "form" to form, "disabled" to disabled, "formnovalidate" to noValidate,
            "data-dir" to if (label in BACKWARD_LABELS) "back" else null, *attributes.toTypedArray(),
        ) {
            if (iconName != null) icon(iconName, IconStyle.Small)
            text(label)
        }
    }

    /** A link that looks like a button (navigation without a post). */
    fun linkButton(label: String, href: String, kind: ButtonKind = ButtonKind.Text, iconName: String? = null, extraClass: String? = null, attributes: List<Pair<String, Any?>> = emptyList()): Html = html {
        element(
            "a", "class" to classes("btn", kind.cssClass, if (iconName != null) "icon-lead" else null, "state", extraClass), "href" to href,
            "data-dir" to if (label in BACKWARD_LABELS) "back" else null, *attributes.toTypedArray(),
        ) {
            if (iconName != null) icon(iconName, IconStyle.Small)
            text(label)
        }
    }

    /** A note after a group (12/16 sp, 16 dp in). */
    fun note(text: String): Html = html { element("p", "class" to "gnote") { text(text) } }

    /** A copy row: monospace text that one tap selects (`user-select: all`), and a Copy button with the script. */
    fun copyRow(text: String, id: String, copyText: String = text, label: String = "Copy", copied: String = "Copied", extraClass: String? = null, secret: Boolean = false): Html = html {
        element("div", "class" to classes("copyrow", extraClass)) {
            element("span", "class" to "mono", "id" to id, "data-copy-text" to copyText, "data-secret" to secret) { text(text) }
            element(
                "button", "type" to "button", "class" to "ibtn state", "data-copy" to "#$id", "data-copied" to copied, "aria-label" to label,
                "hidden" to true, "data-js-only" to true,
            ) { icon("content_copy") }
        }
    }
}
