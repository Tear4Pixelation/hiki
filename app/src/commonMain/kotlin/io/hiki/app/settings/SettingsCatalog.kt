package io.hiki.app.settings

import androidx.compose.ui.graphics.vector.ImageVector
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.SpellingSymbols

// What Settings and Workspace settings have, for their sidebars and "Search settings" (ui-settings.md §2, §3;
// ui-settings-split.md §2): the areas in their groups, and every setting with the words it is found by. Only what
// applies here is listed (no Members without a hosted workspace, no Servers and accounts on the web, Wallpaper colours
// only on Android 12+).

/** What this device and session offer; decides which areas and settings exist. */
internal data class SettingsAvailability(
    /** The open workspace's name (Workspace settings' chip), or null without one. */
    val workspaceName: String? = null,
    /** The open workspace lives on a server with accounts (Members, Sharing). */
    val hasMembers: Boolean = false,
    /** The open workspace is a personal one: its Members & Groups is "Who has access" (ui-agents.md §2, M9.2). */
    val personalWorkspace: Boolean = false,
    /** The current server's name (the Account group's label and the Account page's Server section), or null without a server. */
    val serverName: String? = null,
    /** Several servers can be added (desktop, Android); false on the web, which one server serves. */
    val hasServerList: Boolean = false,
    /** The user is a server admin (Administration). */
    val isServerAdmin: Boolean = false,
    /** A hosted account on the server (Account & security, devices, sign out). */
    val hasAccount: Boolean = false,
    /** The server answers the agents API (M9.4): Account → Agents (ui-agents.md §4). */
    val hasAgents: Boolean = false,
    val dynamicColor: Boolean = false,
    /** Menu colours applies here: the formatting bar and menus of a two-pane window (not phones). */
    val hasSidebar: Boolean = false,
    /** The signed-in account's display name: the Account group reads "Jan · Ontic cloud" (§2.2). */
    val accountName: String? = null,
    /** The open workspace is on this computer (local mode, §2.4): "On this computer" → "This computer", no Agents. */
    val localWorkspace: Boolean = false,
    /** Workspace settings exist: a workspace is open and the user is in it (page guests have none, §2.3). */
    val hasWorkspaceSettings: Boolean = workspaceName != null,
    /** The web app: the This device group is labelled "App" (§2.4). */
    val isWeb: Boolean = false,
    /** A workspace Admin or a server admin: Storage on General (ui-storage.md, §2.3). */
    val seesStorage: Boolean = false,
    /** Hiki's own spelling and grammar checking is here: the Spelling page. */
    val hasSpelling: Boolean = false,
    /** The keyboard corrects (Android, iOS): a switch on Spelling, or on Editing without [hasSpelling]. */
    val hasKeyboardAutocorrect: Boolean = false,
) {
    val hasServer: Boolean get() = serverName != null
}

/**
 * A sidebar item: one page of Settings or Workspace settings, in [group] (blank: no header); [userInitials] draws the
 * 20 dp user avatar instead of [icon] (Account).
 */
internal data class SettingsArea(
    val destination: SettingsDestination,
    val label: String,
    val icon: ImageVector,
    val group: String,
    val keywords: List<String>,
    val testTag: String,
    val userInitials: String? = null,
) {
    val scope: SettingsScope get() = destination.scope
}

/** A searchable setting: [label] on [destination]; [settingId] is the row that highlights (null: the page itself). */
data class SettingEntry(
    val settingId: String?,
    val label: String,
    val destination: SettingsDestination,
    val keywords: List<String> = emptyList(),
)

internal object SettingIds {
    const val THEME = "appearance.theme"
    const val DYNAMIC_COLOR = "appearance.dynamicColor"
    const val MENU_COLORS = "appearance.menuColors"
    const val FONT_THEME = "appearance.fontTheme"
    const val TEXT_SIZE = "appearance.textSize"
    const val INTERFACE_SCALE = "appearance.interfaceScale"
    const val ANIMATIONS = "appearance.animations"
    const val PAGE_WIDTH = "editing.pageWidth"
    const val SMART_QUOTES = "editing.smartQuotes"
    const val INLINE_MENUS = "editing.inlineMenus"
    const val AUTO_PAIR = "editing.autoPair"
    const val DATE_FORMAT = "editing.dateFormat"
    const val TIME_FORMAT = "editing.timeFormat"
    const val TAB_WIDTH = "editing.tabWidth"
    const val CODE_LIGATURES = "editing.codeLigatures"
    const val INLINE_COMMENTS = "editing.inlineComments"
    const val SPELLING_LINK = "editing.spelling"
    const val SPELL_CHECK = "spelling.spelling"
    const val GRAMMAR_CHECK = "spelling.grammar"
    const val KEYBOARD_AUTOCORRECT = "spelling.keyboardAutocorrect"
    const val ADD_SPELL_LANGUAGE = "spelling.addLanguage"
    const val DETECT_SPELL_LANGUAGES = "spelling.detectLanguages"
    const val SPELL_WORDS = "spelling.words"
    const val SHOW_PRESENCE = "account.showPresence"
    const val SERVER_IDENTITY = "server.identity"
    const val SERVER_VERSION = "server.version"
    const val SERVER_SYNC = "server.sync"
    const val SERVER_ACCOUNT = "server.account"
    const val SERVER_SECURITY = "server.security"
    const val SERVER_DEVICES = "server.devices"
    const val SERVER_ADMIN = "server.administration"
    const val SERVER_DEVICE_ACTIONS = "server.onThisDevice"
    const val WORKSPACE_NAME = "workspace.name"
    const val WORKSPACE_ICON = "workspace.icon"
    const val WORKSPACE_STORAGE = "workspace.storage"
    const val WORKSPACE_ORGANIZATION = "workspace.organization"
    const val WORKSPACE_SHARE_LOCAL = "workspace.shareLocal"
    const val WORKSPACE_AGENTS_ALLOWED = "workspace.agentsAllowed"
    const val WORKSPACE_ALLOW_PUBLISHING = "workspace.allowPublishing"
    const val WORKSPACE_PUBLIC_SITE = "workspace.publicSite"
    const val WORKSPACE_PUBLISH_WHOLE = "publicSite.wholeWorkspace"
    const val WORKSPACE_SITE_ADDRESSES = "publicSite.addresses"
    const val WORKSPACE_PAGE_ADDRESSES = "publicSite.pageAddresses"
    const val MEMBERS_LIST = "members.list"
    const val MEMBERS_ADD = "members.add"
    const val MEMBERS_GROUPS = "members.groups"
    const val MEMBERS_INVITE_LINKS = "members.inviteLinks"
    const val MEMBERS_BLOCKED = "members.blocked"
    const val SERVERS_LIST = "servers.list"
}

/**
 * Workspace settings → Sharing → "Allow publishing" (docs/publish.md §1, ui-settings-split.md §2.3): searchable, and
 * where the Publish tab's "Publishing is off" points (SettingsController.reveal).
 */
internal val AllowPublishingEntry = SettingEntry(
    SettingIds.WORKSPACE_ALLOW_PUBLISHING, "Allow publishing", SettingsDestination.WorkspaceSharing,
    listOf("publish", "public site", "web", "website", "internet"),
)

internal object SettingsGroups {
    const val PREFERENCES = "Preferences"
    const val THIS_DEVICE = "This device"
    const val APP = "App"
    const val ON_THIS_COMPUTER = "On this computer"

    /** Workspace settings' items have no group header. */
    const val NONE = ""
}

/** The Account group's label: the account, "Jan · Ontic cloud" (ui-settings-split.md §2.2). */
internal fun accountGroupLabel(availability: SettingsAvailability): String {
    val server = availability.serverName.orEmpty()
    return availability.accountName?.let { name -> if (server.isEmpty()) name else "$name · $server" } ?: server
}

/** [scope]'s sidebar items, in order (ui-settings-split.md §2.2, §2.3). */
internal fun settingsAreas(availability: SettingsAvailability, scope: SettingsScope): List<SettingsArea> =
    if (scope == SettingsScope.Workspace) workspaceAreas(availability) else personalAreas(availability)

/** Both dialogs' items: Settings first, then Workspace settings. */
internal fun settingsAreas(availability: SettingsAvailability): List<SettingsArea> =
    personalAreas(availability) + workspaceAreas(availability)

private fun personalAreas(availability: SettingsAvailability): List<SettingsArea> = buildList {
    val serverName = availability.serverName
    if (serverName != null) {
        if (availability.localWorkspace) {
            // §2.4: the local server's page as today, under "On this computer".
            add(
                SettingsArea(
                    SettingsDestination.Server, "This computer", IdentitySymbols.Computer, SettingsGroups.ON_THIS_COMPUTER,
                    listOf("server", "local", "computer", "version", "connect"), "settings-area-account",
                ),
            )
        } else {
            val group = accountGroupLabel(availability)
            add(
                SettingsArea(
                    SettingsDestination.Server, "Account", IdentitySymbols.Person, group,
                    listOf("account", "profile", "password", "security", "devices", "server", "privacy", "sign out", "admin", "version"),
                    "settings-area-account",
                    userInitials = io.hiki.app.accounts.initialsOf(availability.accountName ?: serverName),
                ),
            )
            if (availability.hasAgents) {
                add(SettingsArea(SettingsDestination.AccountAgents, "Agents", io.hiki.app.icons.FontSymbols.SmartToy, group, listOf("agents", "mcp", "ai", "keys", "claude", "bot"), "settings-area-agents"))
            }
        }
    }
    add(SettingsArea(SettingsDestination.Appearance, "Appearance", MaterialSymbols.Palette, SettingsGroups.PREFERENCES, listOf("theme", "dark", "colours", "colors", "font", "text size", "interface scale", "zoom"), "settings-area-appearance"))
    add(SettingsArea(SettingsDestination.Editing, "Editing", PropertySymbols.EditNote, SettingsGroups.PREFERENCES, listOf("editor", "typing", "quotes", "code", "dates", "comments"), "settings-area-editing"))
    if (availability.hasSpelling) {
        add(SettingsArea(SettingsDestination.Spelling, "Spelling", SpellingSymbols.Spellcheck, SettingsGroups.PREFERENCES, listOf("spell check", "grammar", "languages", "dictionary"), "settings-area-spelling"))
    }
    val deviceGroup = if (availability.isWeb) SettingsGroups.APP else SettingsGroups.THIS_DEVICE
    if (availability.hasServerList) {
        add(SettingsArea(SettingsDestination.ServersAndAccounts, "Servers and accounts", IdentitySymbols.SwitchAccount, deviceGroup, listOf("sync", "add server", "sign in", "accounts"), "settings-area-servers"))
    }
    add(SettingsArea(SettingsDestination.About, "About Hiki", DatabaseSymbols.Info, deviceGroup, listOf("version", "about"), "settings-area-about"))
}

private fun workspaceAreas(availability: SettingsAvailability): List<SettingsArea> = buildList {
    if (!availability.hasWorkspaceSettings || availability.workspaceName == null) return@buildList
    add(SettingsArea(SettingsDestination.WorkspaceGeneral, "General", IdentitySymbols.Tune, SettingsGroups.NONE, listOf("workspace", "name", "icon", "rename", "storage"), "settings-area-workspace-general"))
    // §2.4: a local workspace has General only.
    if (availability.hasMembers && !availability.localWorkspace) {
        add(
            SettingsArea(
                SettingsDestination.WorkspaceMembers, if (availability.personalWorkspace) "Who has access" else "Members & Groups", IdentitySymbols.Group, SettingsGroups.NONE,
                listOf("people", "roles", "invite", "share", "guests", "group", "team", "invite link", "join", "blocked"), "settings-area-members",
            ),
        )
        add(
            SettingsArea(
                SettingsDestination.WorkspaceSharing, "Sharing", io.hiki.app.icons.ShareSymbols.Share, SettingsGroups.NONE,
                listOf("publish", "public", "web", "agents", "share"), "settings-area-sharing",
            ),
        )
    }
}

/** Every setting that "Search settings" finds, on the pages that exist in either dialog (labels are the rows' headlines). */
internal fun settingEntries(availability: SettingsAvailability): List<SettingEntry> = buildList {
    val appearance = SettingsDestination.Appearance
    add(SettingEntry(SettingIds.THEME, "Theme", appearance, listOf("dark mode", "light", "night", "system")))
    if (availability.dynamicColor) add(SettingEntry(SettingIds.DYNAMIC_COLOR, "Wallpaper colours", appearance, listOf("dynamic colour", "color", "material you", "accent")))
    if (availability.hasSidebar) add(SettingEntry(SettingIds.MENU_COLORS, "Menu colours", appearance, listOf("menus", "formatting bar", "vibrant", "standard", "colors")))
    add(SettingEntry(SettingIds.FONT_THEME, "Font theme", appearance, listOf("font", "typeface", "typography", "heading font", "custom theme", "weights", "serif")))
    add(SettingEntry(SettingIds.TEXT_SIZE, "Text size", appearance, listOf("font", "zoom", "bigger", "smaller", "scale", "larger")))
    add(SettingEntry(SettingIds.INTERFACE_SCALE, "Interface scale", appearance, listOf("zoom", "ui scale", "density", "dpi", "hidpi", "bigger", "smaller", "size", "display")))
    add(SettingEntry(SettingIds.ANIMATIONS, "Animations", appearance, listOf("motion", "reduce motion", "reduced", "transitions")))

    val editing = SettingsDestination.Editing
    add(SettingEntry(SettingIds.PAGE_WIDTH, "Page width", editing, listOf("full width", "wide", "column", "margins", "layout")))
    add(SettingEntry(SettingIds.SMART_QUOTES, "Smart quotes and dashes", editing, listOf("curly", "apostrophe", "typography", "punctuation", "en dash")))
    add(SettingEntry(SettingIds.AUTO_PAIR, "Close brackets and quotes", editing, listOf("auto pair", "autoclose", "parentheses", "braces", "backticks", "typing", "type over", "markers", "bold", "italic", "skip")))
    add(SettingEntry(SettingIds.INLINE_MENUS, "Slash and link menus", editing, listOf("commands", "/", "[[", "markdown", "shortcuts", "autocomplete")))
    add(SettingEntry(SettingIds.TAB_WIDTH, "Tab width", editing, listOf("indent", "spaces", "tab size", "code blocks")))
    add(SettingEntry(SettingIds.CODE_LIGATURES, "Ligatures", editing, listOf("font", "arrows", "code blocks", "monospace")))
    add(SettingEntry(SettingIds.DATE_FORMAT, "Date format", editing, listOf("dates", "calendar", "locale", "iso", "day month year")))
    add(SettingEntry(SettingIds.TIME_FORMAT, "Time format", editing, listOf("clock", "24-hour", "12-hour", "am pm", "times")))
    add(SettingEntry(SettingIds.INLINE_COMMENTS, "Inline comments", editing, listOf("comments", "margin", "icons only", "beside the text")))

    val spelling = if (availability.hasSpelling) SettingsDestination.Spelling else editing
    if (availability.hasSpelling) {
        add(SettingEntry(SettingIds.SPELL_CHECK, "Spelling", spelling, listOf("spell check", "mistakes", "typos", "proofread")))
        add(SettingEntry(SettingIds.GRAMMAR_CHECK, "Grammar", spelling, listOf("mistakes", "proofread", "sentences")))
    }
    if (availability.hasKeyboardAutocorrect) {
        add(SettingEntry(SettingIds.KEYBOARD_AUTOCORRECT, "Keyboard autocorrect", spelling, listOf("spelling", "suggestions", "corrections", "auto-correct")))
    }
    if (availability.hasSpelling) {
        add(SettingEntry(SettingIds.ADD_SPELL_LANGUAGE, "Add language", spelling, listOf("languages", "spell check", "download", "variant", "british", "american")))
        add(SettingEntry(SettingIds.DETECT_SPELL_LANGUAGES, "Detect new languages", spelling, listOf("automatic", "spell check")))
        add(SettingEntry(SettingIds.SPELL_WORDS, "Your words", spelling, listOf("dictionary", "add word", "names", "ignore")))
    }

    val serverName = availability.serverName
    if (serverName != null) {
        val account = SettingsDestination.Server
        add(SettingEntry(SettingIds.SERVER_IDENTITY, serverName, account, listOf("server", "instance", "host", "address", "mode", "image")))
        add(SettingEntry(SettingIds.SERVER_VERSION, "Version", account, listOf("server", "release", "update")))
        add(SettingEntry(SettingIds.SERVER_SYNC, "Sync", account, listOf("synced", "offline", "changes waiting")))
        if (availability.hasAccount) {
            add(SettingEntry(SettingIds.SERVER_ACCOUNT, "Your account", account, listOf("username", "profile", "name")))
            add(SettingEntry(SettingIds.SERVER_SECURITY, "Password", account, listOf("account & security", "change password")))
            add(SettingEntry(SettingIds.SERVER_SECURITY, "Two-step verification", account, listOf("2fa", "authenticator", "security")))
            add(SettingEntry(SettingIds.SERVER_SECURITY, "Recovery codes", account, listOf("2fa", "backup codes", "security")))
            add(SettingEntry(SettingIds.SERVER_DEVICES, "Your devices", account, listOf("sessions", "sign out other devices", "browsers")))
            add(SettingEntry(SettingIds.SHOW_PRESENCE, "Show others when I'm on a page", account, listOf("presence", "privacy", "online", "who's here", "avatars", "invisible", "hide me")))
            add(SettingEntry(SettingIds.SERVER_DEVICE_ACTIONS, "Sign out", account, listOf("log out", "logout", "remove from this device")))
        }
        if (availability.isServerAdmin) add(SettingEntry(SettingIds.SERVER_ADMIN, "Server administration", account, listOf("admin", "users", "backups", "logs")))
    }
    if (availability.hasServerList) {
        add(SettingEntry(SettingIds.SERVERS_LIST, "Add server", SettingsDestination.ServersAndAccounts, listOf("connect", "sync", "sign in", "accounts")))
    }
    if (availability.workspaceName != null && availability.hasWorkspaceSettings) {
        val general = SettingsDestination.WorkspaceGeneral
        add(SettingEntry(SettingIds.WORKSPACE_NAME, "Name", general, listOf("workspace name", "rename", "title")))
        add(SettingEntry(SettingIds.WORKSPACE_ICON, "Icon", general, listOf("workspace icon", "image", "logo", "avatar", "picture")))
        if (availability.localWorkspace) {
            add(SettingEntry(SettingIds.WORKSPACE_SHARE_LOCAL, "Share this workspace", general, listOf("move", "server", "share", "sync")))
        } else if (availability.hasMembers) {
            if (availability.seesStorage) add(SettingEntry(SettingIds.WORKSPACE_STORAGE, "Storage used", general, listOf("storage", "quota", "space", "full", "size")))
            add(SettingEntry(SettingIds.MEMBERS_LIST, "Member roles", SettingsDestination.WorkspaceMembers, listOf("admin", "editor", "viewer", "remove", "people")))
            add(SettingEntry(SettingIds.MEMBERS_ADD, "Add people", SettingsDestination.WorkspaceMembers, listOf("invite", "username", "share", "members")))
            add(SettingEntry(SettingIds.MEMBERS_GROUPS, "Groups", SettingsDestination.WorkspaceMembers, listOf("group", "team", "new group", "managers")))
            add(SettingEntry(SettingIds.MEMBERS_INVITE_LINKS, "Invite links", SettingsDestination.WorkspaceMembers, listOf("invite link", "join", "link", "uses", "expires")))
            add(SettingEntry(SettingIds.MEMBERS_BLOCKED, "Blocked", SettingsDestination.WorkspaceMembers, listOf("block", "unblock", "ban", "revoke")))
            add(AllowPublishingEntry)
            add(SettingEntry(SettingIds.WORKSPACE_PUBLIC_SITE, "Public site", SettingsDestination.WorkspaceSharing, listOf("publish", "site", "domain", "address", "website")))
            // docs/publish.md §11: the Public site page and what is on it.
            add(SettingEntry(null, "Published sites", SettingsDestination.WorkspacePublicSite, listOf("public site", "website", "publish", "web", "versions")))
            add(SettingEntry(SettingIds.WORKSPACE_PUBLISH_WHOLE, "Publish the whole workspace", SettingsDestination.WorkspacePublicSite, listOf("public site", "website", "all pages", "everything")))
            add(SettingEntry(SettingIds.WORKSPACE_SITE_ADDRESSES, "Custom addresses", SettingsDestination.WorkspacePublicSite, listOf("domain", "host", "url", "public site", "subdomain", "hostname")))
            add(SettingEntry(SettingIds.WORKSPACE_PAGE_ADDRESSES, "Page addresses", SettingsDestination.WorkspacePublicSite, listOf("url", "slug", "link", "alias", "public site", "permalink")))
            add(SettingEntry(SettingIds.WORKSPACE_AGENTS_ALLOWED, "Agents allowed", SettingsDestination.WorkspaceSharing, listOf("agents", "mcp", "ai", "bots")))
        }
    }
    add(SettingEntry(null, "About Hiki", SettingsDestination.About, listOf("version", "release")))
}

/** One category in the search results: the area and its matching settings (all of them; the sidebar shows 5). */
internal data class SettingsSearchGroup(val area: SettingsArea, val settings: List<SettingEntry>)

/** The matches of a query (ui-settings.md §3, alternative A): categories that match or hold a matching setting. */
internal data class SettingsSearchResults(val query: String, val groups: List<SettingsSearchGroup>) {
    val isEmpty: Boolean get() = groups.isEmpty()

    /** Setting ids that match, for the highlight on the page. */
    val matchingIds: Set<String> get() = groups.flatMap { group -> group.settings.mapNotNull { it.settingId } }.toSet()

    fun hasMatchesOn(destination: SettingsDestination): Boolean = groups.any { it.area.destination == destination.area }

    /** The matches in [scope]'s dialog (ui-settings-split.md §2.1 "Search finds both"). */
    fun inScope(scope: SettingsScope): SettingsSearchResults = SettingsSearchResults(query, groups.filter { it.area.scope == scope })
}

/** The search's words: lower case, without accents. */
internal fun searchWords(query: String): List<String> = foldAccents(query.trim().lowercase()).split(Regex("\\s+")).filter { it.isNotEmpty() }

/** Lower-case text without the common Latin accents, so "colour" finds "Colour" and "ä" finds "a". */
internal fun foldAccents(text: String): String = buildString(text.length) {
    for (character in text) {
        append(
            when (character) {
                'à', 'á', 'â', 'ã', 'ä', 'å' -> 'a'
                'è', 'é', 'ê', 'ë' -> 'e'
                'ì', 'í', 'î', 'ï' -> 'i'
                'ò', 'ó', 'ô', 'õ', 'ö' -> 'o'
                'ù', 'ú', 'û', 'ü' -> 'u'
                'ç' -> 'c'
                'ñ' -> 'n'
                'ß' -> 's'
                else -> character
            },
        )
    }
}

/** Case- and accent-insensitive substring match; every word of the query must match one of [texts]. */
internal fun matchesSearch(words: List<String>, texts: List<String>): Boolean {
    if (words.isEmpty()) return false
    val folded = texts.map { foldAccents(it.lowercase()) }
    return words.all { word -> folded.any { it.contains(word) } }
}

internal fun searchSettings(query: String, areas: List<SettingsArea>, entries: List<SettingEntry>): SettingsSearchResults {
    val words = searchWords(query)
    if (words.isEmpty()) return SettingsSearchResults(query, emptyList())
    val groups = areas.mapNotNull { area ->
        val settings = entries.filter { it.destination.area == area.destination && matchesSearch(words, listOf(it.label) + it.keywords) }
        val areaMatches = matchesSearch(words, listOf(area.label) + area.keywords)
        if (areaMatches || settings.isNotEmpty()) SettingsSearchGroup(area, settings) else null
    }
    return SettingsSearchResults(query, groups)
}

/** The ranges of [label] that the query's words match (shown in 600 weight). */
internal fun matchedRanges(label: String, query: String): List<IntRange> {
    val folded = foldAccents(label.lowercase())
    return searchWords(query).flatMap { word ->
        buildList {
            var start = folded.indexOf(word)
            while (start >= 0 && word.isNotEmpty()) {
                add(start until start + word.length)
                start = folded.indexOf(word, start + word.length)
            }
        }
    }
}
