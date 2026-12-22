package io.hiki.server.accounts

/**
 * The consent page's short built-in list of well-known MCP clients (ui-oauth.md decisions 4 and 5): their names and
 * the domains they connect from, as their official docs give them (fetched 2026-11-20):
 *
 * - **Claude** (claude.ai, Claude Desktop and mobile, Claude Code): callback `https://claude.ai/api/mcp/auth_callback`
 *   (and `https://claude.com/api/mcp/auth_callback`), metadata documents under `claude.ai`; Claude Code's redirect is a
 *   loopback address.
 * - **ChatGPT** (developer mode connectors): callback `https://chatgpt.com/connector_platform_oauth_redirect` (older
 *   `https://chatgpt.com/aip/…/oauth/callback`), and `https://platform.openai.com/apps-manage/oauth` for the platform.
 *
 * A known app at one of its domains never gets the "First time" tag; a client **named** like one of them from any
 * other domain gets the warning tone. Names are compared on letters and digits only, case-insensitively, as words of
 * the name ("ChatGPT Bridge" matches, "Chatgptish" doesn't), so a lookalike can't slip by with a space or a dash.
 */
internal object KnownOAuthApps {
    class App(val label: String, val nameWords: Set<String>, val domains: Set<String>)

    val apps: List<App> = listOf(
        App("Claude", setOf("claude", "anthropic"), setOf("claude.ai", "claude.com", "anthropic.com")),
        App("ChatGPT", setOf("chatgpt", "openai"), setOf("chatgpt.com", "openai.com")),
    )

    /** The known app [domain] belongs to (the domain itself or a subdomain of it), or null. */
    fun appOfDomain(domain: String): App? {
        val host = domain.lowercase().trimEnd('.')
        return apps.firstOrNull { app -> app.domains.any { host == it || host.endsWith(".$it") } }
    }

    /** The known app a client [name] claims to be, or null. */
    fun appNamed(name: String): App? {
        val words = name.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toSet()
        val joined = words.joinToString("")
        return apps.firstOrNull { app -> app.nameWords.any { it in words || it == joined } }
    }
}
