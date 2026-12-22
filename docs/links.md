# Hiki: links (roadmap item "Representation of Page Links")

Status: **decided 2026-11-26** (custom text: option A, the title attribute; favicons: passed through undecoded). The UI (atomic links, the edit popup) is being mocked up separately; this file is the
non-UI groundwork: how a page link records custom text, how bare URLs are recognised, and the favicon proxy.

The user's decisions (2026-11-26): links become **atomic WYSIWYG items** in the editor; a click opens a popup to edit
the target and the text, **Ctrl/Cmd+click** opens the link. This applies to page links, web links `[text](https://…)`
and bare URLs. A page link shows **the target page's current title** (linked, not copied) unless **custom text** is set,
in which case it shows the custom text. Web-link favicons come **through the server** so viewers' devices never contact
the sites.

## 1. Custom text vs. the live title

### 1.1 Today

`[Label](hiki:page/<uuid>)` (editor.md §7, §10). The editor always shows the target's current title; the label is a
snapshot written at insertion (`[[`, `/page`, drag-and-drop of pages) and is only shown for a broken link (unknown page,
page in the trash) and used by the Markdown export for links whose target is not part of the export. Nothing in the
file says whether the label was typed by a person, so "custom text" can't be told apart from a stale title.

What reads the syntax: `InlineParser.parsePageLink` (exactly `(hiki:page/` + UUID + `)`), `DisplayProjection`,
`MarkdownExport.pageLink` (regex, same exact form), `MoveContentPlanning.PAGE_LINK` (finds `hiki:page/<uuid>` anywhere),
`McpPlaces` (finds the UUID anywhere), and the app's editor code through `InlineSpan`. **An old client** (any released
app before this change) parses only the exact form; anything else in the parentheses makes the whole link plain text,
shown as raw Markdown.

### 1.2 Options

| | Default link | Custom link | Old clients | Elsewhere (GitHub, Pandoc, our export) | Migration |
|---|---|---|---|---|---|
| **A. Title attribute** | `[Title](hiki:page/<id>)` (unchanged) | `[Text](hiki:page/<id> "custom")` | Default: unchanged. Custom: raw Markdown until the app updates | Valid CommonMark; the title is a tooltip "custom" (the export drops it) | **None**: every existing link already is a default link |
| B. Query or fragment | unchanged | `[Text](hiki:page/<id>?text=custom)` or `#custom` | Custom: raw Markdown | Valid; the marker is part of an (already meaningless) URL | None |
| C. Empty label = default | `[](hiki:page/<id>)` | `[Text](hiki:page/<id>)` | Both parse; custom shows the title (graceful) | An empty link is invisible outside Hiki; no fallback text for broken links | **Every existing link** rewritten in every workspace (block edits on live data, races with offline edits) |
| C'. Marker in the label | `[Title](…)` | `[=Text](…)`, `[Text​](…)` … | Custom shows the title | The marker leaks into every other renderer and every copy | None |
| D. Rule: label = title ⇒ default | `[Title](…)` | `[Other](…)` | Both parse | Fine | None, but renames turn defaults into "custom" |
| D'. D + rewrite on rename | as D | as D | as D | Fine | None; each rename edits every linking block |

Why not the others:
- **B** has A's old-client cost without A's portability (a query on a `hiki:` URL is not a standard place for
  presentation), and a fragment collides with the future "link to a block" (`hiki:page/<id>#<block>`).
- **C** needs a migration of all page links in production and loses the broken-link fallback; and today's empty
  label already means "no snapshot". Its one advantage (no title snapshot readable by people without access to the
  target) is covered below by A's refresh rules.
- **C'** puts Hiki-only markup into text people copy out.
- **D** is wrong after every rename. **D'** has to edit blocks the renaming user may not be allowed to edit (view-only
  pages, other workspaces, links from pages they can't see), races with offline edits, and floods the feed; a missed
  block silently turns into a "custom" link that never follows the title again.

### 1.3 Decision: A, the title attribute `"custom"` (user, 2026-11-26)

- **Syntax.** A page link is `[Label](hiki:page/<uuid>)` (**default**) or `[Label](hiki:page/<uuid> "custom")`
  (**custom**): exactly one space, then the literal title `"custom"` in double quotes, then `)`. Any other title
  (`'custom'`, `"Custom"`, `"x"`, two spaces) is not a page link and stays text, so there is one spelling per meaning and
  the round trip is byte-exact. The label is escaped as today (`[`, `]`, `\`).
- **Display.** Default: the target's current title; broken (unknown, no access, in the trash): the stored label, error
  colour, struck through (as today). Custom: the label, always; broken: the label, error colour, struck through.
- **Old clients** (released apps before this change; the web app is served by the server, so it is never old) show a
  custom link as its raw Markdown, which stays editable and is kept as it is. Nothing is lost; the apps update
  themselves. A default link looks the same as before on every client. **No ops version bump:** the operations don't
  change, only the text inside a block.
- **Migration: none.** Every existing link is a default link, which is what it was meant to be (nobody could set custom
  text before).

#### Snapshot labels of default links

The label of a default link is a fallback only (broken links, the export of a link whose target is outside the
export, clients and tools without the page tree). Rules:
- **Written fresh** at insertion: `[[`, `/page`, the link popup's "Use page title", page drag-and-drop, paste of a
  copied page link.
- **Refreshed on edit, free of charge:** when the editor writes a block (the user changed it anyway), every default
  link in it whose target title is known and differs gets the current title as its label, in the same `block.editText`.
  No extra operation, no edit of blocks nobody is editing.
- **Concurrent refreshes converge (server repair, 2026-11-28):** two devices that refresh the same stale label at the
  same moment each insert the title as text deltas, and the merged label had it twice (or interleaved). The server
  (`ServerLinkSnapshots`, after the comment healing) repairs exactly that race, read from the character ids, per
  default link in a block a `block.textDelta` of the operation wrote (fenced blocks skipped): (1) the label differs
  from the target's current title; (2) the delta inserted into the label, and the label without its characters is
  exactly that title (nothing visible of it deleted); (3) the delta deleted characters inside the label that were
  **already deleted** (it replaced an old label someone else had already replaced). Then the label becomes the title
  again (the delta's characters removed) as a `block.editText` server operation right after; serial, so it
  converges. A deliberate edit deletes visible characters or doesn't insert into a current label, so it is never
  touched: a deleted link, a cleared or deleted block, broken link syntax, a custom link, a label an agent or person
  edited (`block.editText` or a delta), a moved link, text edited around a label, an undo of a refresh. A rename in
  between (label without the delta ≠ the current title) is left alone: never set back to an old title; the next
  editor refresh writes the new one. **A default link's label edited as raw Markdown** (an agent) stays as written:
  the server doesn't fight it, and since a default label is only a snapshot, the next editor that writes the block
  refreshes it once (the documented rule); text meant to stay goes in the custom form. No loop: a repaired label is
  the current title, which no refresh changes. An operation followed by a repair is not relayed live (LiveRelayRule:
  nothing may be appended to it); the feed brings both. Chosen over "only one device refreshes" (no device knows who
  else is editing, offline included) and over a server-side refresh, which would put titles into labels that readers
  without access to the target can read: the repair only restores a label that was already there (A23;
  `CanaryLeakTest`). Tests: `LinkSnapshotRefreshTest` (the race, each deliberate edit, rename, undo, no loop),
  `LiveRelayRuleTest.aDeltaTheLinkRepairFollowsIsNotRelayedLive`.
- **Not refreshed on rename.** Never rewrite other blocks (D' above).
- **Export:** a default link always uses the target's **current** title when the exporter knows it (the export reads
  the page tree), else the snapshot. A custom link uses its label.
- **Privacy note:** the snapshot is readable by everyone who can read the block, including people who can't open the
  target. That is today's behaviour; the refresh-on-edit rule keeps it as current as the block, not more. A link
  whose target the viewer can't see shows the snapshot as a broken link (unchanged).

#### Writing links

- `[[` and `/page` write default links (unchanged: `[Title](hiki:page/<id>)`).
- The popup (UI to come): editing the text to something **other than the target's current title** writes a custom
  link; clearing it, choosing "Use page title", or typing exactly the current title writes a default link with the
  current title as snapshot (so a link whose text equals the title follows renames: the least surprising reading).
  Changing the target of a default link writes the new target's title.
- Paste: Hiki's own copy carries the Markdown, so the mode survives. Pasting `[Text](hiki:page/<id>)` from outside is a
  default link.
- **"Copy link"** in the link popover (approved 2026-11-27) copies a page link as its Markdown, exactly what Done
  would write for the popover's current target and text: `[Title](hiki:page/<id>)`, or
  `[Text](hiki:page/<id> "custom")` for custom text (`EditorLinks.copiedPageLink`). The clipboard holds only that plain
  text, so other apps get the Markdown too, and pasting it into a Hiki block gives the link (the field stores Markdown;
  nothing is escaped). A web link copies its URL.
- **"Restore page"** on a broken link to a trashed page shows only when the viewer may restore that page: the same
  check as the server's `page.restore` footprint (Edit on the page; plus `CreateTopLevel` when it goes to the top
  level), answered from the device's access replica by `PageChangeAccess.canRestore`. The Trash dialog now asks the
  same and hides Restore it would refuse. Otherwise the link offers only "Choose another page". Local workspaces
  allow everything.

#### MCP

- **read_page** returns blocks as Markdown with every **default** link's label replaced by the target's current title
  when the agent can read the target (else the stored snapshot), and custom links verbatim. The agent sees what a person
  sees.
- **update_page / append_to_page / create_page** take the text as written. `[X](hiki:page/<id>)` is a default link
  (whatever X is: an agent that read a page and writes it back keeps its default links); `[X](hiki:page/<id> "custom")`
  sets custom text. The tool descriptions say so in one sentence.

#### The core API for the UI (built with this file)

`core/…/markdown/PageLinks.kt` (built 2026-11-26, `PageLinksTest`):
- `InlineSpan.customLabel` (true for the `"custom"` form); `InlineSpan.content` stays the label;
  `InlineParser.pageLink(label, target, custom = false)`.
- `PageLinkSyntax.write(target, label, custom)`; `linksIn(text)` and `linkAt(text, offset)` give `PageLinkInfo`
  (target, label unescaped, custom, raw range).
- `shownText(link, currentTitle)` and `isBroken(currentTitle)`: the text the UI draws and the broken state.
- `edit(target, enteredText, currentTitle, fallbackLabel)`: the Markdown the popup writes (default vs. custom by the
  rules in "Writing links"); `replace(text, link, markdown)` puts it into the block.
- `refreshSnapshots(text, titleOf)` and `defaultLinkTargets(text)`: stale default labels relabelled. Wired into the
  export (`ExportPageBuilder`) and MCP `read_page`; **not yet** into the editor's write path (the UI work: refresh when
  the editor writes a block anyway).
- `DisplayProjection` shows a custom link's label instead of the title (so today's editor already shows custom text).

## 2. Web links and bare URLs

### 2.1 Web links

`[Text](https://example.com/path)`: CommonMark inline links whose destination starts with `http://` or `https://`
(case-insensitive), no spaces, balanced parentheses (CommonMark's rule), an optional title which Hiki keeps but does
not show. The text is always the link's own (there is no live title). `mailto:` and other schemes stay plain text for
now. The favicon shown before the text comes from the proxy (§3), keyed by the URL's host.

### 2.2 Bare URLs (autolinks)

A bare URL is shown as a link (atomic in the editor, Ctrl/Cmd+click opens it) but **stays plain text in the file**: no
rewrite to `[url](url)`, so the Markdown is what was typed and renders as an autolink in GFM too.

**What counts** (a subset of GFM's extended autolinks):
1. It starts with `https://`, `http://` (case-insensitive) or `www.`; `www.` links open as `https://www.…`.
2. The character before it is the start of the text, whitespace, or one of `(` `[` `{` `<` `"` `'` `*` `_` `~`. So
   `xhttps://a.b` and `foo.www.a.b` are not links.
3. After the scheme (or `www.`) comes a **host**: labels of letters, digits, `-` and `_` (Unicode letters allowed, for
   IDNs), separated by dots, at least one dot, and no `_` in the last two labels; or an IPv4 address; or a bracketed IPv6
   address. `localhost` (no dot) counts only with a scheme. An optional `:port` (1–5 digits) follows.
4. The URL then runs until whitespace, `<`, or the end of the text (`"`, `'`, `` ` `` and control characters end it too).
5. **Trailing punctuation** is removed, repeatedly, from the end:
   - `?` `!` `.` `,` `:` `;` `*` `_` `~` `'` `"`;
   - a closing `)` when the URL has more `)` than `(` (so `https://en.wikipedia.org/wiki/Foo_(bar)` keeps its `)` and
     `(see https://a.b/c)` doesn't); the same for `]` / `[` and `}` / `{`;
   - an `&name;` entity-like tail (GFM's rule), e.g. `https://a.b/?x=1&amp;`.
6. What remains must be longer than the scheme and host's first label (`https://` alone or `www.` alone is not a link).
7. Not inside code spans, code blocks, math, inline formulas, page links or web links, nor escaped (`\https://…` is not
   a link: the backslash escapes nothing, so this is the one Hiki-only rule; it lets a person keep a URL as text).

Examples: `see https://a.b/c.` → `https://a.b/c`; `(https://a.b/c_(d))` → `https://a.b/c_(d)`;
`https://a.b/?q=1&x=2;` → `https://a.b/?q=1&x=2`; `www.example.com/x,` → `www.example.com/x`; `http://localhost:8090/`
→ link; `www.localhost` → not a link.

## 3. Favicon proxy (server)

The server fetches and caches favicons for web-link hosts; the apps ask only their own server. A viewer's device
never contacts the linked site (the user's privacy decision, 2026-11-26).

### 3.1 Route

`GET /api/v1/favicon?host=<host>` inside `authenticated`, **hosted mode only** (signed-in users; agents and link holders
are refused by their route allowlists; a local-mode server has no such route and its workspaces show globes). `host` is a host name or IP literal, never a URL: it
is lowercased, IDNs must arrive as Punycode (the app converts), at most 253 characters, labels by the hostname rules,
an optional `:443` is dropped; anything else (paths, ports other than 443, userinfo, IP literals of special-use ranges)
is 400 `invalidHost`.

- 200 with the site's icon **as fetched** (at most 100 KB), typed by its sniffed format (§3.3): `image/png`,
  `image/x-icon`, `image/gif`, `image/jpeg`, `image/webp` or `image/bmp`; `Cache-Control: private, max-age=86400`,
  `X-Content-Type-Options: nosniff`, `Content-Security-Policy: default-src 'none'; sandbox`,
  `Content-Disposition: inline; filename="favicon"`.
- 404 `noFavicon` (also cached on the client for a day): no icon, or one we can't use. The app shows the generic globe.
- 429 `rateLimited` with `Retry-After`: the per-user limit.
- 503 `faviconsOff`: the server has the feature off (`HIKI_FAVICONS=off`).

### 3.2 Fetching

Only `https` on port 443. (Plain `http` is not fetched: it would need a second, unencrypted code path for a favicon;
nearly every site serves its icon over https.) Order:
1. `https://<host>/favicon.ico`;
2. if that gives no usable icon: `https://<host>/` (the first 256 KB), whose `<link rel="icon">`,
   `<link rel="shortcut icon">` and `<link rel="apple-touch-icon">` hrefs are tried, best first (PNG/ICO before others;
   the size closest to 64), at most 3 candidates, each an absolute or relative `https` URL on port 443 (other hosts
   allowed: CDNs).

**Every request** (each candidate and each redirect hop, at most 3 redirects per candidate, at most 8 requests per
host in total) goes through the same checks, reusing the OAuth metadata fetch's pinned transport
(`PinnedMetadataTransport`, accounts/ClientMetadataFetcher.kt):
- the host is resolved by the server; **every** resolved address must be outside `SpecialUseAddresses` (loopback,
  private, link-local incl. 169.254.169.254, CGNAT, unique-local, multicast, documentation, mapped/embedded IPv4 forms…);
  any forbidden one refuses the request (no "pick a good one");
- the connection goes **only to the checked address** through the one-shot `CONNECT` tunnel (no second DNS lookup, so
  DNS rebinding can't swap it); TLS, SNI and the certificate check are the HTTP engine's;
- redirects are never followed by the engine; the fetcher reads `Location`, resolves it against the request URL and
  starts the checks again (https, port 443, addresses);
- limits: 5 s per request, 15 s per host in total, `Accept-Encoding: identity`;
- body caps: 100 KB for an icon, 256 KB for the start page (more: refused, never truncated and used).

**Content types**: a declared type that is `image/*` other than SVG, `application/octet-stream`, or none; and in
every case the bytes must sniff as one of the allowed formats (§3.3). SVG (by type or by content), HTML and anything
else: no icon.

### 3.3 No decoding on the server (deploy.md D1 kept; user decision 2026-11-26)

The server **never decodes** a favicon. It recognises the format by its **magic bytes** only
(`server/…/favicons/FaviconFormats.kt`): PNG, ICO (`ICONDIR`, type 1, 1–255 images), GIF87a/89a, JPEG (`FF D8 FF`),
WebP (`RIFF…WEBP`), BMP (`BM` + an info header size). Anything that starts like SVG, XML, HTML (`<` after an optional
BOM and whitespace) or gzip is refused first, also when an image magic follows. The bytes are cached and served as they
came, with the **fixed** `Content-Type` of the sniffed format (never the site's), `nosniff` and a sandboxed CSP, so a
polyglot can't run as a document in a browser. The **clients decode** with their own image stack (Skia on desktop and
web, Android's decoders) and pick the best ICO frame themselves; an image they can't decode shows the globe.

Rejected (user, 2026-11-26): a pure-Kotlin decoder on the server (a second decoder next to D1's "none"), and clients
uploading a normalised PNG back (any client could poison the shared cached icon; the load saved is one fetch per host
per TTL).

### 3.4 Cache and limits

- **Disk cache** in `<data>/favicons/`: one file per host, named by the SHA-256 of the host (no host names in file
  names): a 13-byte header (magic, fetched-at seconds, format) and the icon's bytes, or a **negative** entry (format 0, no
  bytes); an entry whose bytes no longer sniff as its format is ignored. TTL: 7 days for
  icons, 1 day for misses; expired entries are fetched again on the next request and replaced by the new answer (a failed
  fetch becomes a miss). At most 5,000 files; above that, the oldest tenth is deleted. No schema change, no backup content (the cache
  directory is skipped by backups and can be deleted any time).
- **Concurrent requests** for one host share one fetch; at most 4 fetches at once server-wide.
- **Rate limit** (`AttemptLimiter`): cache hits are free; a fetch costs 1 against 60 a minute and 600 a day per user.
- The server does the fetching, so production needs **outbound HTTPS (443)**; deploy.md §3 "Favicons" says how. Until
  the unit allows it, every fetch fails (cached as misses) and the apps show globes. `HIKI_FAVICONS=off` turns the
  proxy off (503 `faviconsOff`).

### 3.5 App seam

`app/…/links/FaviconSource.kt`: `interface FaviconSource { suspend fun favicon(host: String): FaviconResult }`
(`Icon(bytes, mediaType)`, `None`, `Unavailable`; the app decodes `bytes` itself and shows the globe when it can't), with `ServerFaviconSource` (the route above, through the workspace's server
connection) and `LocalFaviconSource` for "On this computer" workspaces, which never contacts anything and always answers
`None` (the globe).
