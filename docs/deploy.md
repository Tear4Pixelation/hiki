# Deploying a hosted Hiki server

How to run `hiki-server` in **hosted mode** (accounts.md A36) on any Linux server: start it once with the URL it will
have, copy the one-time setup link it prints, and put Caddy (or nginx) in front. The **Quick start** below does that in
a few commands, as a container or as a binary under systemd; the sections after it are the details (configuration,
sandboxing, proxies, firewall, backups, updates, a checklist to verify it). The last section is the **security review**
of 2026-11-17: what was found, what was fixed, and what still needs a decision.

```
Internet ──443/TLS──▶ Caddy (or nginx) ──http://127.0.0.1:8090──▶ hiki-server (container, or user hiki under systemd)
         ──80──────▶  (redirect to https only)
```

## Quick start

**The release** is one archive, `hiki-server-<version>-linux-x64.tar.gz`: the `hiki-server` binary, the web app
(`web/`, found next to the binary, nothing to configure), a `Caddyfile`, the systemd unit `hiki.service`, the Podman
Quadlet `hiki.container`, a `Dockerfile` and `compose.yaml`, the deploy configurator `hiki-setup`, and the third-party
notices. The containers use the published image **`ghcr.io/tear4pixelation/hiki-server:stable`** (also `:<version>`;
built from the same archive by `deploy/publish-image.sh`), so paths A and B update themselves or with one command; the
archive's `Dockerfile` still builds the same image locally (`hiki-setup --image-source build`). Build it with `./gradlew :server:releaseArchiveLinuxX64` (output in `server/build/release/`: the archive and
`hiki-setup` next to it) and copy both to the server (`scp`); everything below runs on the server, with
`hiki.example.com` replaced by your name (a DNS record pointing at the server).

**The easiest way: run `./hiki-setup` next to the tarball.** It asks how Hiki should run (Podman Quadlet rootful or
rootless, podman compose, docker compose, or the binary under systemd), which reverse proxy (Caddy, nginx, Traefik,
Apache httpd, or your own), and the URL, port and data directory of each Hiki server (several URLs: several servers, each
with its own data, behind one proxy configuration). "Advanced options? [no]" covers a proxy on another machine (a
private listen address and `HIKI_TRUSTED_PROXIES`), certificate files you already have, the memory limit, the storage
limits and default quota, and the firewall tool. It writes `hiki-deploy-<name>/` with the units or compose file, the
proxy configuration, a firewall hint and `INSTRUCTIONS.md`: every command below, in order, with your answers filled in
(also printed at the end). It installs, starts and changes nothing itself: no `sudo`, no podman, docker or systemctl
calls, no writes outside that folder. Without questions: `./hiki-setup --runtime podman --method quadlet --rootful
--proxy caddy --url https://hiki.example.com --yes` (`./hiki-setup --help` lists the options). No answer weakens the
defaults below (`UserNS=auto`, read-only, no capabilities, loopback port, the systemd sandbox); where a choice brings a
trade-off (docker without `userns=auto`, podman compose, plain http to a proxy elsewhere), `INSTRUCTIONS.md` says so.

By hand, the three paths below are the same commands.

**How it starts:** the first start gets the URL (`--url`, or `hiki-server set-url <url>` before the first start); it is
stored in the data directory (`server.conf`), so later starts need no flags or environment. Until the first admin
exists, every start prints a block with a one-time setup link (`https://hiki.example.com/setup/…`): open it and create
the admin account. The server listens on `127.0.0.1:8090` and trusts `X-Forwarded-For` only from loopback, which is
where Caddy connects from. A different `--url` later is refused; change it on purpose with `hiki-server set-url`.

Three ways, same binary behind the same Caddy: **A. Podman Quadlet** (recommended for safety), **B. docker compose**
(the most common), **C. binary and systemd**.

### A. Podman Quadlet (recommended for safety)

Podman ≥ 4.7 with systemd (tested with 4.9 and 6.2). `hiki.container` runs the server as a systemd service in its own unprivileged uid range
(`UserNS=auto`: user 10001 inside is some uid ≥ 100000 on the host, overlapping no host user and no other container),
with `NoNewPrivileges`, no capabilities, a read-only root and the port on the host's loopback only. The data lives in
**`/srv/hiki/data`**; to put it elsewhere, change the one `Volume=` line in `hiki.container` (and the paths below).
The image comes from the registry (`AutoUpdate=registry`; Podman's timer keeps it current, §8).
Rootful (as root, the usual server setup):

```sh
mkdir ~/hiki && tar xzf hiki-server-0.8.0-dev-linux-x64.tar.gz --strip-components=1 -C ~/hiki && cd ~/hiki
sudo install -d -m 0700 /srv/hiki/data
sudo podman run --rm --network none --userns=auto -v /srv/hiki/data:/data:U,Z ghcr.io/tear4pixelation/hiki-server:stable set-url https://hiki.example.com
sudo install -m 0644 hiki.container /etc/containers/systemd/
sudo systemctl daemon-reload && sudo systemctl start hiki
sudo systemctl enable --now podman-auto-update.timer
sudo journalctl -u hiki | grep -o 'https://[^ ]*/setup/[^ ]*' | tail -1
```

Rootless (as an ordinary user; nothing runs as root, the service starts at boot thanks to linger):

```sh
mkdir ~/hiki && tar xzf hiki-server-0.8.0-dev-linux-x64.tar.gz --strip-components=1 -C ~/hiki && cd ~/hiki
sudo install -d -o $USER -m 0700 /srv/hiki/data
podman run --rm --network none --userns=auto -v /srv/hiki/data:/data:U,Z ghcr.io/tear4pixelation/hiki-server:stable set-url https://hiki.example.com
mkdir -p ~/.config/containers/systemd && cp hiki.container ~/.config/containers/systemd/
sudo loginctl enable-linger $USER
systemctl --user daemon-reload && systemctl --user start hiki
systemctl --user enable --now podman-auto-update.timer
journalctl --user -u hiki | grep -o 'https://[^ ]*/setup/[^ ]*' | tail -1
```

- **`UserNS=auto` needs subordinate ids.** Rootless: your user's line in `/etc/subuid` and `/etc/subgid` with at least
  65536 ids (most distributions add `you:100000:65536` when creating the user; else
  `sudo usermod --add-subuids 100000-165535 --add-subgids 100000-165535 $USER`, then `podman system migrate`).
  Rootful: a `containers` line in both files, e.g. `containers:2147483647:2147483648` (Fedora/RHEL ship it; else add
  it). Without it the start fails with an error about no subordinate ids; don't drop `UserNS=auto`, add the range.
- **Ownership is automatic.** `:U` hands the data directory to the container's uid on every start (the uid range is
  picked per start, so there is no manual `chown`); `:Z` relabels it on SELinux hosts (Fedora, RHEL) and is ignored
  elsewhere. To look inside it: `sudo ls /srv/hiki/data` (rootful), `podman unshare ls /srv/hiki/data` (rootless).
  A named podman volume instead of a host path: `Volume=hiki-data:/data:U` (and the same in the `set-url` line).
- **Client addresses:** the unit puts the container on Podman's bridge network (`Network=bridge`), so Caddy's
  connections arrive from a private address of that network (rootless and rootful, Podman 4 to 6), and sets
  `HIKI_TRUSTED_PROXIES` to the private ranges: Hiki believes Caddy's `X-Forwarded-For` and sees the real client.
  That is safe because the port listens on the host's loopback only; never publish it on a public address with this
  setting. (Podman's default network differs by version: slirp4netns before 5.0, pasta since, and pasta hands the
  container the host's own, possibly public, address. Hence the explicit bridge.)
- Quadlet units are enabled by their `[Install]` section on `daemon-reload` (no `systemctl enable`). Extra `HIKI_*`
  settings: `Environment=` lines in `hiki.container`, then `daemon-reload` and `restart hiki`. Admin commands:
  `sudo podman exec hiki /opt/hiki/hiki-server admin setup-link` (rootless without `sudo`; §6). Backups land in
  `/srv/hiki/data/backups` (§7).
- **Updates are automatic** (§8): `podman-auto-update.timer` pulls a new `:stable` daily and restarts the unit, and
  goes back to the previous image if the restart fails. Built locally instead (`Image=localhost/hiki-server:latest`,
  `Pull=never`, no `AutoUpdate=`): rebuild from the new archive and restart (§8).

### B. docker compose (the most common)

```sh
mkdir ~/hiki && tar xzf hiki-server-0.8.0-dev-linux-x64.tar.gz --strip-components=1 -C ~/hiki && cd ~/hiki
mkdir data && sudo chown 10001:10001 data               # rootless podman: podman unshare chown 10001:10001 data
docker compose run --rm hiki set-url https://hiki.example.com
docker compose up -d
docker compose logs hiki | grep -o 'https://[^ ]*/setup/[^ ]*' | tail -1
```

With podman, type `podman compose` for `docker compose`. The first command pulls the image from the registry (only
`compose.yaml` is needed; the archive brings it and the Caddyfile). To build it from the archive instead: `build: .`
and `image: localhost/hiki-server:latest` in `compose.yaml`, then `docker compose up -d --build` for updates. `compose.yaml` publishes the port on the host's loopback only (`127.0.0.1:8090`), keeps the
data in `./data` (another place: the one line under `volumes:`, owned by 10001:10001, `:Z` added on SELinux hosts),
restarts unless stopped, and runs read-only, as user 10001, without capabilities and with `no-new-privileges`; a health
check calls `hiki-server healthcheck`. Docker has no per-container `userns=auto`; its equivalent is the optional
daemon-wide `"userns-remap": "default"` in `/etc/docker/daemon.json` (then `chown` the data directory to the remapped
uid instead of 10001). Admin commands:
`docker compose exec hiki /opt/hiki/hiki-server admin setup-link` (§6). Backups land in `~/hiki/data/backups` (§7).
**Update** (§8): `docker compose pull && docker compose up -d`. **Roll back:** pin the previous version
(`image: ghcr.io/tear4pixelation/hiki-server:<version>`) and `docker compose up -d` (schema migrations are
forward-only: restore the backup Hiki made before the migration if the new version already ran).

### C. Binary and systemd

```sh
tar xzf hiki-server-0.8.0-dev-linux-x64.tar.gz && cd hiki-server-0.8.0-dev-linux-x64
sudo useradd --system --home-dir /var/lib/hiki --shell /usr/sbin/nologin hiki
sudo install -d -m 0755 /opt/hiki && sudo cp -r hiki-server web /opt/hiki/ && sudo chown -R root:root /opt/hiki
sudo install -d -o hiki -g hiki -m 0700 /var/lib/hiki
sudo -u hiki /opt/hiki/hiki-server set-url https://hiki.example.com --data /var/lib/hiki
sudo install -m 0644 hiki.service /etc/systemd/system/ && sudo systemctl daemon-reload && sudo systemctl enable --now hiki
sudo journalctl -u hiki | grep -o 'https://[^ ]*/setup/[^ ]*' | tail -1
```

The unit is §3's sandboxed one; extra `HIKI_*` settings (the limits of §2) go in `/etc/hiki/hiki.env` if you need any.
**Update** (§8): backup, `sudo install -m 0755 hiki-server /opt/hiki/hiki-server`, replace `/opt/hiki/web`,
`sudo systemctl restart hiki`.

### All three: Caddy, firewall, backups

```caddyfile
hiki.example.com {
	reverse_proxy 127.0.0.1:8090
}
```

That is the whole `/etc/caddy/Caddyfile` Hiki needs (the archive's copy has the optional log redaction of §4): Caddy
gets the certificate, redirects http, passes WebSockets through and sets `X-Forwarded-For` itself.
`sudo systemctl reload caddy`, then open the setup link. **Firewall:** only SSH, 80 and 443 open (§5; `ufw allow 80,443/tcp`).
**Backups** are built in and daily (§7); copy them off the machine. Then run the checks of §9.

**Container or binary?** Both run the same binary behind the same Caddy. The **container** is the one to pick for
"anywhere": it brings its own userland (glibc, libcrypt), so it runs the same on any distribution with docker or podman,
updates and rollbacks are an archive swap and a rebuild, and it is isolated by namespaces, a read-only root and no
capabilities. The **binary** is the lightest (no container runtime, ~18 MB of RAM idle) and its systemd sandbox (§3) is
the tighter one, on any glibc distribution with systemd. Already running docker or podman, or unsure: the container;
with podman, the Quadlet (A) over compose: `UserNS=auto` gives the container a uid range of its own, which docker
can't do per container.

## 1. What you need

- A Linux server (x86-64), 1 GB RAM is enough (measured, "RAM" in §10: ~18 MB idle, ~45 MB with 50 sessions, ~170 MB
  peak with a 10,000-page workspace streamed to 10 devices at once).
- A DNS name pointing at it, e.g. `hiki.example.com`.
- The release archive (Quick start), or its parts: the **native** server binary `hiki-server`
  (`./gradlew :server:linkReleaseExecutableLinuxX64`, output `server/build/bin/linuxX64/releaseExecutable/hiki-server.kexe`)
  and the web app bundle (`./gradlew :app:wasmJsBrowserDistribution`). SQLite and libsodium are linked in statically, and
  so are libcurl, OpenSSL and nghttp2 (Ktor's Curl engine, for the OAuth client metadata fetch, M9.8); the binary needs
  only glibc's own libraries (`libc`, `libm`, `libcrypt.so.1`, `libresolv`, `libgcc_s`) and `libz.so.1` (zlib, on every
  distribution), and nothing is downloaded at run time. That fetch also needs a **CA bundle** (Debian/Ubuntu's
  `ca-certificates`, `/etc/ssl/certs/ca-certificates.crt`; Fedora, openSUSE, Alpine and Arch paths are found too, or set
  `SSL_CERT_FILE`); without one, or with `no_proxy` set in the server's environment (libcurl would connect past the
  pinned address), the server prints "client metadata documents are off" at start and Claude and ChatGPT register
  instead (DCR). The server decodes no images (D1). The JVM build works too (`installJvmDist`), with more RAM
  and the sandbox exceptions noted below.
- Caddy 2.7+ **or** nginx 1.25+, or docker / podman with compose for the container.

## 2. Install

```sh
sudo useradd --system --home-dir /var/lib/hiki --shell /usr/sbin/nologin hiki
sudo install -d -o root -g root -m 0755 /opt/hiki /etc/hiki
sudo install -o root -g root -m 0755 hiki-server /opt/hiki/hiki-server
# The web app (read-only for the service); served because it sits next to the binary:
sudo cp -r web /opt/hiki/web && sudo chown -R root:root /opt/hiki/web
```

The binary and the web app belong to root and are read-only for the service: a compromised process can't replace them.
The data directory is created by systemd (`StateDirectory=hiki`, mode 0700, owner `hiki`), or by hand before
`set-url` (Quick start C).

### Configuration

Each setting comes from the first of: a command-line option (`--url`, `--port`, `--host`, `--data`), the environment
variable, the data directory's `server.conf` (written by the first `--url`/`--port`/`--host` and by `set-url`; mode
0600), the default. `hiki-server --help` lists them all.

| Setting | Default | Why it matters |
|---|---|---|
| `--url`, `HIKI_PUBLIC_ORIGIN` | none: local mode | Exactly the URL users type, no trailing slash, no path (`--url` and `set-url` refuse anything else). Requests whose `Host` differs are refused (403 `forbiddenHost`, DNS rebinding); state-changing requests and socket upgrades whose `Origin` differs are refused (403 `forbiddenOrigin`, CSRF). `https://` makes the session cookie `__Host-hiki_session; Secure` and turns on `Strict-Transport-Security`. `http://` only on this machine or a private network, else refused unless `HIKI_ALLOW_INSECURE=1` (don't). The first `--url` is stored; a different `--url` later is refused (exit 2) and `hiki-server set-url <url>` changes it (everyone signs in again at the new address). The environment variable overrides the stored URL without storing it. |
| `--port`, `HIKI_PORT` | 8090 with a URL (18740 in local mode) | The port the proxy connects to. |
| `--host`, `HIKI_HOST` | `127.0.0.1` | Keep loopback. The proxy terminates TLS; the server must not be reachable directly (the container listens on `0.0.0.0` inside, published on the host's loopback only). |
| `HIKI_TRUSTED_PROXIES` | `127.0.0.1,::1` when listening on loopback, else nobody (the container: loopback and the private networks) | Comma-separated addresses or CIDR networks whose `X-Forwarded-For` is used for rate limits, session lists and audit (the right-most address that isn't a trusted proxy); `none` for nobody. **Untrusted behind a proxy, every user shares the proxy's address**: one attacker's ten wrong passwords a minute then lock everyone out of signing in. Set to anything but your proxy, clients could spoof their address. With rootless podman's default network (`podman run` without compose) connections arrive from the host's own address: use compose, or set this to that address. |
| `--data`, `HIKI_DATA_DIR` | `~/.local/share/hiki` | Absolute path. Holds `server.conf`, the databases, keys and backups. |
| `HIKI_WEB_DIR` | `web/` next to the binary, if it has an `index.html` | The web app to serve at `/`. Its `spelling/` holds the engine and languages for spell checking (tools/spelling-web/README.md); without it the web app offers none. |

Optional `/etc/hiki/hiki.env` (mode 0640, root:hiki), read by the unit if it exists, for anything not stored, e.g. the
limits below. Comments only on their own lines: systemd's EnvironmentFile keeps a trailing `# …` as part of the value.

**DoS limits and the storage quota** (A35, D2; hosted mode only, the defaults are A35's; `0` switches a limit off; a
malformed value keeps the default). Refusals are `429 rateLimited` with `Retry-After` (the apps wait that long, then go
on by themselves) or `413 quotaExceeded`; neither names anything about the workspace.

| Variable | Default | What it limits |
|---|---|---|
| `HIKI_LIMIT_PUSH_OPERATIONS_PER_MINUTE` | 600 | Operations a signed-in session pushes a minute (a token bucket: a burst of 600, then 10 a second). Anonymous link sessions keep A25's 120 per session and 1,000 per link. |
| `HIKI_LIMIT_FULL_FEEDS_PER_SESSION` | 1 | Full diffs (a new device, a lost or foreign cursor) one session streams at once. |
| `HIKI_LIMIT_FULL_FEEDS` | 4 | Full diffs streamed at once server-wide; more wait in line, first come first served. |
| `HIKI_LIMIT_FEED_QUEUE_SECONDS` | 20 | How long a full diff waits for its turn before `429` (`Retry-After: 5`). |
| `HIKI_LIMIT_INCREMENTAL_FEEDS_PER_MINUTE` | 60 | Incremental feeds a minute per replica (one device's copy of one workspace). |
| `HIKI_LIMIT_ACCESS_COMMANDS_PER_MINUTE` | 120 | Writes through the JSON API per user: sharing, members, groups, blocks, links, invite links, organizations, workspace settings, hide and seen (pushes and icon uploads have their own limits; reads are free). |
| `HIKI_WORKSPACE_QUOTA_MB` | 1000 | The storage quota of a workspace without its own, until a server admin sets another default in `/admin/storage` (which then wins). Usage is the database's used pages plus the icon; a full workspace takes no new content or uploads (`413`) but still takes deletes (below), its members keep their changes on their devices. Per workspace: the row's menu in `/admin/storage` (a quota, or **No limit**). |
| `HIKI_STORAGE_LIMITS` | `on` | `off` starts the server with storage limits off: no push or upload is refused for its size, whatever the quotas; usage is still measured and shown. The **Storage limits** switch in `/admin/storage` overrides it once flipped (undoable, audited `settings.changed`). |

**Operation-log compaction** (docs/rtc-r5.md §4, R5.1, workspace schema 20). Each workspace's log keeps structure
(moves, deletes, renames, properties) 90 days or 1M rows, as before, and **typing** (`block.textDelta`-only
operations) only `HIKI_LOG_TEXT_RETENTION`; older typing is folded into 10-minute page-activity rows. The job runs
at start and hourly, in batches of 500 rows between other writes; each run logs one line per workspace, and
`/admin` (Overview, "Sync since start" → **Typing log retention**) shows the totals.

| Variable | Default | What it does |
|---|---|---|
| `HIKI_LOG_TEXT_RETENTION` | `7d` | How long typing stays in the log, as `7d`, `24h`, `90m`. `off`: the job doesn't run at all (typing is kept like structure). |
| `HIKI_LOG_TEXT_PRUNING` | `delete` (since the release after 26.11.4.0; 26.11.4.0: `dry-run`) | `delete`: typing older than the retention is deleted (resends of it are still answered as duplicates). `dry-run`: nothing is deleted; every run logs and shows what it **would** delete. |

The first release with R5.1 (26.11.4.0) shipped as a **dry run**; **the next release deletes by default**
(`TextLogRetention.DEFAULT_PRUNING = Delete`, R5.1's second step). Its first run on an updated server deletes every
typing operation older than 7 days in batches of 500 (250,000 a run; a big log takes a few hourly runs), so the first
backups after the update are the last to hold them. A dry-run log line looks like:

```
text log retention (dry-run, keep 7d): would delete 1234 typing operations (512 KB) of 3 devices, oldest received
2026-11-21T09:12:44Z; dry-run total 1234 operations (512 KB); 40 page-activity buckets updated
```

**Switching from the dry run to deleting** (after the soak: the dry-run totals look plausible, no errors in the log):

- *On one server, now:* set `HIKI_LOG_TEXT_PRUNING=delete` (in `/etc/hiki/hiki.env`, the Quadlet's or compose
  file's environment) and restart. The next run deletes every typing operation older than 7 days in batches of
  500 (250,000 a run; a big log takes a few hourly runs). The lines then say `deleted …` and the admin row "Deleted …".
- *For everyone, the next release:* done (`TextLogRetention.DEFAULT_PRUNING = TextLogPruning.Delete` since the
  release after 26.11.4.0); `HIKI_LOG_TEXT_PRUNING=dry-run` keeps a server on the dry run.
- *Back off:* `HIKI_LOG_TEXT_PRUNING=dry-run` (stops deleting; what was deleted stays deleted, page activity has its
  summary) or `HIKI_LOG_TEXT_RETENTION=off`. Deleted log rows are only gone from the live file: older backups still
  hold them. Free pages are reused by SQLite; the live file isn't vacuumed, backups are
  (`VACUUM INTO`), so they shrink at once.

**Epoch reset** (docs/rtc-r5.md §3, R5.2, OPS 23, workspace schema 21, client migration 18). A block's text CRDT
state only grows (tombstones). **Hard path:** a write that would take a state past `4 × text + 64 KB` (or 256
replicas) is applied and the block is reset (`block.reseed`: same text, fresh seed, version + 1) **in the same
commit**, instead of being rejected as before. **Soft path:** after each compaction run (start + hourly) blocks over
the soft threshold, without a text write for the idle time and not open in any socket, are reset (at most 1,000 a run,
commits of 100). The old state is archived 90 days in `text_epochs`; an offline device's operations that still name
its ids are translated by the server (no conflict copy unless the archive row is gone). Each run logs one line per
workspace (`Epoch reset <workspace>: on; this run N soft; since start S soft, H hard, T translated, F fallback copies;
archive R rows (B B)`), and `GET …/sync/health` has `epochs`. Soak signals: resets per day, translations, **fallback
copies (must stay 0)**, conflict copies per day (must not rise), rejected operations (must stay 0 for text).

| Variable | Default | What it does |
|---|---|---|
| `HIKI_RTC_RESEED` | `on` | `off`: no new resets (kill switch). Translation stays on (needed for resets already made); a write past the hard limit is rejected again, as before R5.2. |
| `HIKI_RTC_RESEED_SOFT_FACTOR` | `8` | Soft threshold: state bytes over `factor × text UTF-8 bytes + bytes`. |
| `HIKI_RTC_RESEED_SOFT_BYTES` | `49152` (48 KB) | The constant part. **Starts high** (in practice only the hard path resets) for the first soak week; the approved target is `16384` (8 × text + 16 KB). |
| `HIKI_RTC_RESEED_IDLE` | `30m` | No text write for this long before a soft reset. `0s`: no idle requirement. |

On a **dev server**, `HIKI_RTC_RESEED_SOFT_FACTOR=0 HIKI_RTC_RESEED_SOFT_BYTES=1 HIKI_RTC_RESEED_IDLE=0s` resets
every block with a state at each compaction run (restart the server to run one) — the browser test of rtc-r5.md §9.
Rollback: the schema is forward only (a binary rollback means restoring the pre-update backup); prefer
`HIKI_RTC_RESEED=off`. Older apps (OPS 21/22) need nothing: a reset block is an ordinary plain block to them, and their
stale deltas are translated by the server.

**When a workspace is full** (usage at or over its quota, limits on): a push is accepted only if every change of every
operation in it is one that can't grow stored data (`FullWorkspaceRules`, shared by server and apps): `page.delete`,
`block.delete`, `savedView.delete`, `type.delete`, `property.delete`, `value.delete`, `page.removeType`, and
`type.setIcon` without an icon. Each of them rewrites one existing row in place (a deleted flag, a cleared field). Any
other change (new content, renames, moves, text edits even when shorter, restores, bulk changes, unknown kinds) makes
the whole push `413`; nothing of it applies. Icon uploads are refused; removing the icon is not an upload and always
works. Accepted deletes still cost the server a log line and row versions, so past a **grace** of 1 % of the quota (at
least 1 MB) even they are refused, with the same body. Deleted things go to the trash and stay in the database until
the trash is purged: **Delete forever** / **Empty trash** (`page.purge`, accounts.md "Trash purging") remove the rows,
lower the usage at once, and are accepted when full and even past the grace (a push of only purges). Otherwise an admin
raises the workspace's quota, gives it **No limit**, or turns limits off. The apps push their
deletes alone while full, moving them ahead of waiting changes where that can't change any outcome (accounts.md "Built
in M8.10", "Full workspaces").

## 3. systemd unit: `/etc/systemd/system/hiki.service`

The release's `hiki.service` (`deploy/hiki.service` in the repository); the URL is stored in `/var/lib/hiki` by
`set-url` before the first start (Quick start C).

```ini
[Unit]
Description=Hiki server
After=network-online.target
Wants=network-online.target

[Service]
# Started once Hiki sends READY (migrations and pre-update backup done, port open); an exit before is a failed start.
Type=notify
User=hiki
Group=hiki
Environment=HIKI_DATA_DIR=/var/lib/hiki
EnvironmentFile=-/etc/hiki/hiki.env
ExecStart=/opt/hiki/hiki-server
Restart=on-failure
RestartSec=2s
WorkingDirectory=/var/lib/hiki
StateDirectory=hiki
StateDirectoryMode=0700
UMask=0077

# Resource limits (A35, A37): the defaults' ceiling is ~200 MB; 512 MB leaves room.
MemoryMax=512M
TasksMax=256
LimitNOFILE=4096

# Sandboxing
NoNewPrivileges=yes
ProtectSystem=strict
ReadWritePaths=/var/lib/hiki
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
ProtectKernelTunables=yes
ProtectKernelModules=yes
ProtectKernelLogs=yes
ProtectControlGroups=yes
ProtectClock=yes
ProtectHostname=yes
ProtectProc=invisible
ProcSubset=pid
RestrictNamespaces=yes
RestrictRealtime=yes
RestrictSUIDSGID=yes
LockPersonality=yes
MemoryDenyWriteExecute=yes
RemoveIPC=yes
CapabilityBoundingSet=
AmbientCapabilities=
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
SystemCallArchitectures=native
SystemCallFilter=@system-service
SystemCallFilter=~@privileged
# A filtered call fails with EPERM instead of killing the server.
SystemCallErrorNumber=EPERM
# No outbound connections are needed (no email, no telemetry, no downloads): loopback only.
IPAddressDeny=any
IPAddressAllow=localhost

[Install]
WantedBy=multi-user.target
```

- **Favicons (docs/links.md §3):** the server fetches web-link favicons for its users, so it needs **outbound HTTPS to
  port 443**, which the unit above blocks (`IPAddressDeny=any`). To allow it, replace the two `IPAddress…` lines with
  the single line `IPAddressDeny=0.0.0.0/8 10.0.0.0/8 100.64.0.0/10 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 fc00::/7 fe80::/10`
  and no `IPAddressAllow=` (an allow entry wins over a deny entry in systemd, so `IPAddressAllow=any` would undo the
  list). Loopback stays reachable for the reverse proxy; the list is defence in depth, as the server already refuses
  every special-use address itself, after DNS and on every redirect. Leaving the unit as it is only means every favicon is a globe; or set
  `HIKI_FAVICONS=off` to switch the fetching off entirely. The server never decodes the icons (D1 holds): it passes
  sniffed PNG/ICO/GIF/JPEG/WebP/BMP bytes through with a fixed type, `nosniff` and a sandboxed CSP.
- **JVM build:** remove `MemoryDenyWriteExecute=yes` (the JIT writes code), set `ExecStart` to the distribution's
  `bin/server`, and raise `MemoryMax` (the JVM alone takes ~150 MB; pass `JAVA_OPTS=-Xmx384m` in the env file).
- If the proxy runs on another machine, replace `IPAddressAllow=localhost` with its address, set `HIKI_HOST` to the
  private interface, never a public one, and `HIKI_TRUSTED_PROXIES` to the proxy's address.
- `UMask=0077` makes every file the server creates (`accounts.db`, `workspaces/*.db`, their `-wal`/`-shm`, the server
  image) private to `hiki`. The server also tightens the data directory to 0700 and `server-secret.key` to 0600 at every
  start (S8).

```sh
sudo systemd-analyze verify /etc/systemd/system/hiki.service
sudo systemctl daemon-reload
sudo systemctl enable --now hiki
systemd-analyze security hiki.service      # expect "OK" / an exposure around 1–2
```

The unit was written for this review but could not be run on the review machine (no systemd system instance for the
reviewer); on the first start, check `journalctl -u hiki` for `EPERM` errors and relax the one setting that causes them.

## 4. Reverse proxy

The proxy terminates TLS, redirects http to https, forwards WebSocket upgrades on `/api/v1/sync`, sets
`X-Forwarded-For` to the real client (replacing, never appending to, what the client sent), caps body sizes, and keeps
one-time tokens out of its logs. **Don't add `Strict-Transport-Security` in the proxy**: the server sends it on every
response (`max-age=31536000`), and a second copy is ignored by browsers but confuses scanners. Add `includeSubDomains`
or `preload` only if every subdomain of yours is https-only, by replacing the header in the proxy.

Body sizes: the server's own limits are 1 MB for everything, 4 MB for workspace icon uploads (`…/icon`, refused above
1 MB with a message) and 16 MB for the server image (`/setup/server`, `/admin/server-icon`, `/admin/server/image`, so a
too-large file still reaches the form for its message). A proxy limit of 24 MB lets those messages and files of up to 20 MB (docs/files.md) through; the server
enforces the rest. **One exception:** a backup uploaded for a restore (`/admin/backups/upload`, M8.8) may be as large as
the server's data, up to `HIKI_BACKUP_UPLOAD_LIMIT_MB` (default 4000 MB). The server streams it to disk and checks it
before anything is replaced; give that one path the same limit in the proxy (below), and don't buffer it in memory.

### Caddy (`/etc/caddy/Caddyfile`)

The minimum is the Quick start's two lines (`reverse_proxy 127.0.0.1:8090`): Caddy sets no body limit and no read
timeout, upgrades WebSockets, replaces a client's `X-Forwarded-For` with the real address, and writes no access log
unless told to. The full version below adds a body limit, compression and an access log without one-time tokens.

```caddyfile
hiki.example.com {
	encode zstd gzip
	# 24 MB (files go up to 20 MB) for everything but a backup upload for a restore (/admin/backups/upload: HIKI_BACKUP_UPLOAD_LIMIT_MB, 4000 MB).
	@backupUpload path /admin/backups/upload
	@notBackupUpload not path /admin/backups/upload
	request_body @notBackupUpload {
		max_size 24MB
	}
	request_body @backupUpload {
		max_size 4000MB
	}
	header -Server
	log {
		output file /var/log/caddy/hiki.log
		format filter {
			fields {
				# One-time tokens live in these paths (accounts.md A6), and an app-link sign-in code in /app-callback's
				# query. One regexp per field: /reset/<token> → /reset/REDACTED, /app-callback?code=… → /app-callback?REDACTED.
				request>uri regexp ^(/(?:s|invite|reset|setup|join)/)[^/?]+|^(/app-callback\?).* ${1}${2}REDACTED
				# Our own pages send Referer: https://host/reset/<token> with their form posts (Referrer-Policy: same-origin).
				request>headers>Referer delete
			}
		}
	}
	reverse_proxy 127.0.0.1:8090
}
```

Caddy obtains and renews the certificate itself, redirects port 80, upgrades WebSockets without extra settings, sets
`X-Forwarded-For` to the client's address (`reverse_proxy`'s default), and already redacts `Cookie` and `Authorization` in its logs. Caddy sets no read timeout on proxied streams, so the 30 s
socket pings keep sockets open.

**Custom addresses for published sites** (docs/publish.md §11, optional): the admin adds hosts in `/admin` →
Publishing → Addresses, and Caddy gets their certificates **on demand**, asking Hiki first. Hiki's ask endpoint
`GET /_hiki/tls/allowed?domain=<host>` answers 200 only for an address that is Ready (its DNS points here), and only to
Caddy on the same machine (a loopback peer, or one of `HIKI_TRUSTED_PROXIES`, without forwarding headers; anything
proxied gets 404). In a container (Podman or Docker bridge), Caddy's ask arrives from the bridge gateway, so the
gateway's network must be in `HIKI_TRUSTED_PROXIES`. Use the port Caddy already proxies Hiki to (8090 below; the
published port in a container setup, e.g. 8088). Add a second site block for every other host:

```caddyfile
{
	on_demand_tls {
		ask http://127.0.0.1:8090/_hiki/tls/allowed
	}
}
https:// {
	tls {
		on_demand
	}
	reverse_proxy 127.0.0.1:8090
}
```

Hiki answers such a host with its published sites only (by `Host`): the app, `/api`, `/admin`, sign-in and share links
are 404 there, and no cookie is set.

**`HIKI_PUBLIC_ADDRESSES`** (comma-separated IPs): the DNS check counts a host as pointing here when it resolves to
one of the server's own name's addresses or one listed here. List them when the server's own name resolves elsewhere
(a tunnel, a load balancer), when the server has other public IPs, or when the hosts go through a proxy such as
Cloudflare (then list the addresses the hosts resolve to). The Addresses dialog shows both lists when they don't
match. Restart Hiki after changing it.

**The HTTPS check:** once an address's DNS is Ready, Hiki requests `https://<host>/_hiki/address-probe` from the
server itself and shows the result in `/admin` → Publishing → Addresses. "HTTPS isn't set up on this server" means
Caddy has no certificate for the host and never asked for one: the two blocks above are still commented out. Turn
them on, reload Caddy, then press Check again. The probe's handshake is what makes Caddy fetch the certificate, so
right after that the address may show "Getting certificate" for a minute. The check needs outbound connections to
the server's own public address on port 443: with the systemd unit of §3 (`IPAddressDeny=any`), add those addresses
to `IPAddressAllow=`, or "Hiki can't reach … over HTTPS" shows even when HTTPS works.

### nginx

`/etc/nginx/conf.d/hiki.conf`:

```nginx
map $http_upgrade $connection_upgrade { default upgrade; '' close; }

# Logged URI without one-time tokens (A6) or the app-link code; $request (the raw URI) and $http_referer are never logged.
map $request_uri $hiki_logged_uri {
    ~^/(?<hiki_kind>s|invite|reset|setup|join)/[^/?]+(?<hiki_rest>[^?]*)  /$hiki_kind/REDACTED$hiki_rest;
    ~^/app-callback                                                   /app-callback?REDACTED;
    default                                                           $uri;
}
log_format hiki '$remote_addr [$time_local] "$request_method $hiki_logged_uri" $status $body_bytes_sent $request_time "$http_user_agent"';

server {
    listen 80;
    listen [::]:80;
    server_name hiki.example.com;
    location /.well-known/acme-challenge/ { root /var/www/letsencrypt; }
    location / { return 301 https://$host$request_uri; }
}

server {
    listen 443 ssl;
    listen [::]:443 ssl;
    http2 on;
    server_name hiki.example.com;

    ssl_certificate     /etc/letsencrypt/live/hiki.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/hiki.example.com/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;
    ssl_prefer_server_ciphers off;
    ssl_session_tickets off;

    server_tokens off;
    access_log /var/log/nginx/hiki.access.log hiki;

    client_max_body_size 24m;
    client_header_timeout 15s;     # slow-header clients (slowloris) are dropped here
    client_body_timeout 30s;
    send_timeout 60s;
    keepalive_timeout 30s;

    gzip on;
    gzip_types application/json application/x-ndjson text/css application/javascript application/wasm;

    location = /admin/backups/upload {             # a backup uploaded for a restore (A33): streamed, checked by the server
        client_max_body_size 4000m;                # = HIKI_BACKUP_UPLOAD_LIMIT_MB
        client_body_timeout 300s;
        proxy_request_buffering off;               # straight to the server, never a temp file in nginx
        proxy_read_timeout 600s;                   # the server checks every database before it answers
        proxy_pass http://127.0.0.1:8090;
        include /etc/nginx/hiki_proxy.conf;
    }
    location = /api/v1/sync {                      # the multiplexed WebSocket (A27)
        proxy_pass http://127.0.0.1:8090;
        include /etc/nginx/hiki_proxy.conf;
        proxy_read_timeout 90s;                    # > the server's 60 s ping timeout
        proxy_send_timeout 90s;
    }
    location / {
        proxy_pass http://127.0.0.1:8090;
        include /etc/nginx/hiki_proxy.conf;
    }
}
```

`/etc/nginx/hiki_proxy.conf`:

```nginx
proxy_http_version 1.1;
proxy_set_header Host $host;                        # must equal HIKI_PUBLIC_ORIGIN's host
proxy_set_header X-Forwarded-For $remote_addr;      # replace, never $proxy_add_x_forwarded_for
proxy_set_header X-Forwarded-Proto $scheme;
proxy_set_header Upgrade $http_upgrade;
proxy_set_header Connection $connection_upgrade;
proxy_buffering off;                                # the feed streams NDJSON; keeps proxy RAM flat
proxy_hide_header Server;
```

Optional and harmless: an nginx `limit_req` zone on `/login`, `/signup`, `/invite/`, `/reset/` and
`/api/v1/auth/app/token` (e.g. 30 requests a minute per address) in front of the server's own limits.

## 5. Firewall

Only SSH, 80 and 443 are open; the server's port is loopback-only anyway, the firewall is the second line.

```sh
# ufw
sudo ufw default deny incoming
sudo ufw default allow outgoing
sudo ufw limit 22/tcp          # better: allow 22 only from your own addresses
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw enable
```

```nft
# nftables (/etc/nftables.conf, inet filter input)
table inet filter {
  chain input {
    type filter hook input priority 0; policy drop;
    ct state established,related accept
    iif lo accept
    ip protocol icmp accept
    ip6 nexthdr icmpv6 accept
    tcp dport { 22, 80, 443 } accept
  }
}
```

Also: SSH with keys only (`PasswordAuthentication no`), unattended security updates for the OS
(`unattended-upgrades` on Debian/Ubuntu, `dnf-automatic` on Fedora/RHEL).

## 6. The first admin

On its first start a hosted server prints a **one-time setup link** (A12) to its standard output, i.e. the journal or
the container log, in a block of its own with the link alone on a line:

```sh
sudo journalctl -u hiki -n 50 --no-pager | grep -o 'https://[^ ]*/setup/[^ ]*' | tail -1    # systemd
docker compose logs hiki | grep -o 'https://[^ ]*/setup/[^ ]*' | tail -1                   # container
```

Open it **right away** and create the admin account (then offer yourself 2FA; it's optional but recommended for
admins). Until setup is done, every start prints a new link and the old one stops working (hence `tail -1`); anyone who
can read the journal (root, the `adm` and `systemd-journal` groups) or the container log can read the link, so finish
setup before anyone else could. After setup no further link is printed.

**The admin panel** is at `https://hiki.example.com/admin` (M8.8, A31; server admins only, everyone else gets 404):
accounts and invites, open sign-up and approvals, sessions, the workspace registry (names, sizes, counts; never page
content, A30), storage, **backups and restores** (§7), sign-in rules, the audit log (also written to the journal as one
JSON line per event, `{"audit":"…"}`, and kept one year in `accounts.db`), the server's recent log lines, and the server's
name and image. Dangerous actions (admins, 2FA resets, reset links, deletions, sign-up and 2FA rules, downloads and
restores of backups, the server image) ask for your password again ("Confirm it's you") when the last one is older than
10 minutes. It needs no CLI; the CLI below stays for scripting and recovery.

The admin CLI works on the running server's data directory (A6), as the service user; links print with the stored URL.
Define the one of these two helpers that fits your install:

```sh
hiki() { sudo -u hiki /opt/hiki/hiki-server --data /var/lib/hiki "$@"; }       # systemd install
hiki() { docker compose -f ~/hiki/compose.yaml exec hiki /opt/hiki/hiki-server "$@"; }   # container
hiki admin setup-link
hiki admin create-admin alice "Alice"
hiki admin reset-link alice
hiki admin reset-2fa alice
```

Links printed there are secrets: pass them on out of band. Sign-up is closed by default; D1 and D2, the review's
conditions for opening it, are both fixed ("Go / no-go" in §10).

## 7. Backups and restore

**Backups are built in** (A33, M8.8) and on by default: every day at 03:00 server time the server snapshots every
workspace and `accounts.db` (`VACUUM INTO`: consistent and compacted, writers don't pause) into
`/var/lib/hiki/backups/<UTC time>-<kind>/` with a `manifest.json` of sizes and SHA-256 checksums. With `accounts.db`
come the **published sites' files** (`published/<xx>/<sha-256>`, publish.md §10): every file a published version names
in that snapshot of `accounts.db` (pages, search index, copied images, fallback formula images), so a restore needs
neither regeneration nor the images still being in their workspace. Sundays' backup is the
weekly one; it keeps the newest 7 daily and 4 weekly (change both, the hour, or turn it off on `/admin/backups`). "Back
up now" makes a manual one; manual, safety and uploaded backups stay until you delete them. A failed backup, or none for
two days, shows as a warning on `/admin`.

- **Download** a backup as one `.tar` from its row (after "Confirm it's you"; audited). It contains everything,
  including the password hashes; **not** `server-secret.key` unless you turn on "Include the server key" (then it can
  be restored on another machine without everyone setting up 2FA again).
- **Restore** from its row, or **"Restore from file"** with a `.tar` made by Hiki (streamed to disk, at most
  `HIKI_BACKUP_UPLOAD_LIMIT_MB`). Before anything is replaced the server checks it in a scratch directory: only the files a
  backup has (no paths outside it, no links), the manifest and every checksum, each database opened with
  `trusted_schema = OFF` and `PRAGMA quick_check`, and its schema version (an older one is migrated on the copy; a newer
  one is refused: "made by a newer Hiki"). Then choose:
  - **one workspace**: closed for writes for the few seconds of the swap, its connections closed, then reopened;
  - **the whole server** (accounts too): maintenance mode (every request 503, every socket closed) for the swap, then
    back; you stay signed in only if your session is in the backup. The published sites come back as the backup had
    them: its files are put into `published/`, files no restored version names are removed (they are in the safety
    backup), and storage quotas count the restored versions at once. A backup made before published files were
    backed up still restores: a version's missing files are generated again from its stored bundle when first served
    (images only if still in their workspace).
  Either way a **safety backup** of what is replaced is taken first (listed as "Safety"; restoring it undoes the
  restore), and every restored workspace gets a new incarnation, so the apps ask "Use the server's workspace?" instead
  of silently going back in time (changes made after the backup that the apps still hold go back up as their outbox).
- **Copy backups off the machine** (`/var/lib/hiki/backups` with rsync, or download them): a disk failure takes the
  backups with it. Encrypt copies (`age`, `restic`): backups aren't encrypted at rest yet (G11).
- `ReadWritePaths=/var/lib/hiki` of the unit already covers `backups/`; budget disk for about 11 snapshots
  (Storage on `/admin/storage` shows the total).

**By hand** (an extra copy, or a restore with the server stopped) the data directory holds:

| File | What |
|---|---|
| `accounts.db` (+ `-wal`, `-shm`) | users, password hashes, sessions, invites, settings, audit |
| `workspaces/<id>.db` (+ `-wal`, `-shm`), `workspaces/<id>.icon.png` | every workspace, in clear (no encryption at rest yet, G11) |
| `server-secret.key` | 32 bytes: decrypts TOTP secrets and seals feed cursors. Without it, 2FA can't be checked after a restore |
| `server-icon.png` | the server image |
| `published/<xx>/<sha-256>` | published sites' files, named by content (publish.md §10); `accounts.db` lists which are used |

A consistent copy while the server runs, with the `sqlite3` CLI (`apt install sqlite3`):

```sh
#!/bin/sh
# /usr/local/sbin/hiki-backup — run as root from a timer; keeps 14 days.
set -eu
umask 077
stamp=$(date +%Y%m%d-%H%M%S)
target=/var/backups/hiki/$stamp
mkdir -p "$target/workspaces"
sqlite3 /var/lib/hiki/accounts.db ".backup '$target/accounts.db'"
for db in /var/lib/hiki/workspaces/*.db; do
  sqlite3 "$db" ".backup '$target/workspaces/$(basename "$db")'"
done
cp -p /var/lib/hiki/workspaces/*.icon.png /var/lib/hiki/server-icon.png "$target/" 2>/dev/null || true
# After accounts.db: files get new names, never new content, so this copy has the files the snapshot names (one a
# purge deleted meanwhile is generated again from its version when served).
[ -d /var/lib/hiki/published ] && cp -a /var/lib/hiki/published "$target/"
tar -C /var/backups/hiki -czf "/var/backups/hiki/hiki-$stamp.tar.gz" "$stamp" && rm -rf "$target"
find /var/backups/hiki -name 'hiki-*.tar.gz' -mtime +14 -delete
```

- **Keep `server-secret.key` apart** from the database backups (once, offline, e.g. in your password manager as base64:
  `sudo base64 /var/lib/hiki/server-secret.key`). A stolen backup without the key leaks no second factors (A2).
- Copy the archives off the machine (they contain all content and the password hashes; encrypt them, e.g. `age` or
  `restic`).
- **Restore:** `systemctl stop hiki`, replace the files in `/var/lib/hiki` (owner `hiki`, mode 0600, directories 0700),
  restore `server-secret.key`, `systemctl start hiki`. Test a restore on another machine once.

## 8. Updates

Hiki backs up its data itself before a schema migration and refuses to start when that backup or the migration
fails, so an update that goes wrong leaves a stopped server and a backup, not half-migrated data. The image
`ghcr.io/tear4pixelation/hiki-server` has `:stable` (the latest release; what auto-updates follow) and `:<version>`
(pin it to update only on purpose, or to roll back).

**Podman Quadlet (automatic).** With `AutoUpdate=registry` in the unit, `podman-auto-update.timer` (daily) pulls a new
`:stable` and restarts the unit. Turn it on once, then check it now and then:

```sh
sudo systemctl enable --now podman-auto-update.timer      # rootless: systemctl --user ..., no sudo
sudo podman auto-update --dry-run                          # what would be updated; without --dry-run: now
sudo journalctl -u hiki -n 20 --no-pager
```

Rollback: `podman auto-update` goes back to the previous image when the restarted unit **fails to start**. Hiki tells
systemd it is ready (`READY=1` on `$NOTIFY_SOCKET`) only after its pre-update backup and migrations, once the port is
open, and the unit has `Notify=true`, so "started" means "Hiki is ready": a version that exits before that (the backup
or a migration failed) is rolled back on every supported Podman version (4.9 too). `Notify=healthy` (Podman ≥ 5.2, which
`hiki-setup` uses there instead) also waits for the first passing health check. The binary's `hiki.service` has
`Type=notify` for the same reason. By hand: set `Image=ghcr.io/tear4pixelation/hiki-server:<previous version>`,
`daemon-reload`, restart.

The rollback brings back the old program, not the old data. A failed pre-update backup changes nothing. A migration,
though, commits step by step (each schema step of each database is its own transaction), so the new version can leave
data partly or fully migrated and still exit before it is ready: a later step or another workspace fails,
`accounts.db`'s migration fails after the workspaces' succeeded, or a later startup step fails. The old version then
refuses the newer database ("… is newer than this server") and doesn't start either; the journal says so. Then restore
the **"Before update"** backup the new version made before it migrated anything, by hand, since the admin panel isn't
running: stop the unit, copy `accounts.db` and `workspaces/*.db` from the newest `backups/<UTC time>-preupdate/` over
the data directory's (delete their `-wal`/`-shm` files; keep owner and modes, §7 "Restore"), copy its `published/`
files into the data directory's `published/` (`cp -an`: files are named by content, nothing is overwritten), start it. Hiki keeps the
newest 3 such backups.

**Switch an existing local-build Quadlet to the registry image** (the data directory and the stored URL stay as they
are): in `hiki.container` replace `Image=localhost/hiki-server:latest` and `Pull=never` with

```ini
Image=ghcr.io/tear4pixelation/hiki-server:stable
AutoUpdate=registry
```

then `sudo systemctl daemon-reload && sudo systemctl restart hiki` and enable the timer as above (rootless: `--user`, no
`sudo`). Optionally raise `TimeoutStartSec=` to 300, so the first pull has time. `sudo podman auto-update --dry-run` should list `hiki`.

**docker compose / podman compose:** `cd ~/hiki && docker compose pull && docker compose up -d`. On a schedule, without
extra tools: a cron line or systemd timer running that command (e.g. weekly); container updaters such as Watchtower are
third-party and not set up here. Built locally: extract the new archive over `~/hiki` (`rm -rf ~/hiki/web` first),
`docker compose up -d --build`.

**Podman Quadlet built locally** (`hiki-setup --image-source build`; rootless: no sudo, `systemctl --user`):

```sh
rm -rf ~/hiki/web && tar xzf hiki-server-<version>-linux-x64.tar.gz --strip-components=1 -C ~/hiki
cd ~/hiki && sudo podman build -t localhost/hiki-server:latest . && sudo systemctl restart hiki
```

**Binary and systemd**, from the extracted new release (backup first: "Back up now" on `/admin/backups`):

```sh
sudo install -o root -g root -m 0755 hiki-server /opt/hiki/hiki-server
sudo rm -rf /opt/hiki/web && sudo cp -r web /opt/hiki/web
sudo systemctl restart hiki
sudo journalctl -u hiki -n 20 --no-pager
curl -s https://hiki.example.com/api/v1/health
```

A rollback is the previous version (image tag or archive); restore the backup made before the update if the new
version already migrated the data (schema migrations are forward-only, below).

**Publishing the image** (maintainers): `deploy/publish-image.sh [--build] [--push]` extracts the release archive,
builds its Dockerfile with OCI labels, checks `--version` and the notices, tags `:<version>` and `:stable` (a `-dev`
version only with `--allow-dev`) and pushes with `--push` (after `podman login ghcr.io`), printing the digest.

**Pre-deploy checks** (maintainers), besides the module `jvmTest`s, `:server:compileKotlinLinuxX64` and the large
simulation runs (docs/rtc.md, operations.md §9):

- **Socket, timing or other server changes that run natively:** `./gradlew :server:linuxX64ReleaseTest` (on demand
  only: the task exists only when named, never in `allTests`/`check`; ~8 min to link). It runs the common tests in an
  **optimized (release) test binary**, the build the archive ships. 26.11.3.0 crashed only there: `TimeMark?` state
  read with `elapsedNow()` threw "Unexpected receiver type: …ValueTimeMark" on every live edit (a K/N devirtualization
  miscompile, release only; debug `linuxX64Test` and the JVM passed). Server timing state uses `MonotonicClock`
  Durations, never `kotlin.time.TimeMark`; `LazyNudgeTimeMarkTest` covers the shapes.
- **An OPS_VERSION or `FEED_COMPATIBLE_SINCE` raise:** `/health`'s `minOpsVersion` (`ROW_FEED_OPS_VERSION`) is at least
  `FEED_COMPATIBLE_SINCE`, so the previous release's apps get "update Hiki" (426) rather than a feed they can't read.

### Version scheme

Releases since 26.11.1.0 (the one after 0.9.4.1) are numbered **`YY.MM.batch.patch`**, always with all four parts:
`YY` the year and `MM` the month (always two digits, `26.11`), `batch` the nth feature release of that month (starts at
1), `patch` 0 for the batch itself and counting its fix-only follow-ups (`26.11.1.1`, `26.11.1.2`, …). The next
month's first release is `26.12.1.0`. Ordered part by part as numbers, the versions only ever increase.

- **Single source:** `SERVER_VERSION` in `server/src/commonMain/kotlin/io/hiki/server/HikiModule.kt`. The root
  `build.gradle.kts` reads it (`rootProject.extra["hikiVersion"]`), and from there come the release archive's name
  (`hiki-server-26.11.1.0-linux-x64.tar.gz`), the image tag (`:26.11.1.0`; `publish-image.sh` takes it from the
  archive name), the desktop package version and the Android version. A release bumps that one line.
- **Desktop package** (`:app` `packageVersion`): `YY.MM.batch` (jpackage takes three numeric parts; MSI wants the
  first two ≤ 255 and the third ≤ 65535). A fix-only patch keeps its batch's package version.
- **Android:** `versionName` is the whole version; `versionCode = YY·1000000 + MM·10000 + batch·100 + patch`
  (26.11.1.0 → 26110100), strictly increasing while batch and patch stay below 100 (the build refuses others).
- **Git tag:** `v26.11.1.0` on the release commit (`git tag -a v26.11.1.0`), after the image is pushed.

If the journal shows `Port 8090 is already in use. Is another Hiki server running? Set HIKI_PORT to use another port.`,
the old process (or another service) still holds the port: `sudo ss -ltnp 'sport = :8090'` names it. The server exits
with code 1 then, before it touches the data directory (an address that isn't this machine's is one line too:
`Hiki can't listen on …`). Only a socket that is listening counts: the previous run's closed connections, which linger
in FIN-WAIT-2 or TIME_WAIT for a minute after `systemctl restart`, don't (the check and the server bind with
`SO_REUSEADDR` on Linux).

`hiki-server --help` lists the options, the environment variables and the `admin` commands, `hiki-server --version`
prints the version; both exit without touching a data directory, and an unknown argument or a bad value (a URL with a
path, `http://` on a public host, a relative `--data`) is an error (exit code 2). `hiki-server healthcheck` exits 0 when
the configured server answers `/api/v1/health` (the container's health check).

Schema migrations are forward-only (`accounts.db` and workspace files); keep the backup until the new version has run
for a while.

**Automatic backup before a migration.** When the server starts and any database (a workspace file or `accounts.db`)
has an older schema than the new version, it first writes a whole-server backup in `<data>/backups`, in the same
format as the admin panel's backups: it is listed on `/admin/backups` as "Before update" (note "Before update to
<version>") and can be downloaded or restored there like any other. Only then are the databases migrated (all
workspace files at once). If the backup can't be written (disk full, permissions), the server logs `Could not write the
backup before updating the databases …` and exits without migrating anything; fix the cause and start again. The last 3
pre-update backups are kept; manual, scheduled, safety and uploaded backups are never removed by this. Normal restarts
and a fresh data directory write none. (An M8.4a-or-older `hiki-server.db` is moved and migrated before this check: make
that update's backup by hand.) Watch the project's releases for security fixes; the pinned third-party code (SQLite, libsodium, Ktor) only
changes with a new server build: run the advisory scan of §10 "Dependencies (D7)" for every one.

### Offline web app

The web app starts without a connection and can be installed ("Install app", "Add to Home Screen"). Nothing to
configure on the server: the files ship in the web bundle.

- **Data** never goes through the service worker: it is in SQLite in OPFS, and edits wait in the sync outbox. Offline,
  the start's health check gets no answer (or a 5xx from the proxy), and the app opens the account and workspace
  database it opened last (`webStartMode`, the mode remembered in the accounts registry) instead of the local-only one.
- **The app's files** are cached by a service worker (`app/src/wasmJsMain/resources/service-worker.js`).
  `app/webpack.config.d/service-worker-manifest.js` generates `sw.js` per build: every file the bundle serves (webpack's
  output and the resources, including `composeResources/**` fonts), a version hash over all of them, and `hiki.js`'s SRI
  hash. The cache is versioned and served cache-first, so one build's files are never mixed with another's.
- **What it handles:** only `GET /` and the bundle's own files. The API, the sync socket, `/login`, `/s/l/` links and
  admin pages go to the network unchanged. `/` still asks the server first: signed out, its redirect to `/login` goes
  through; served, or no answer, the cached page of the same build is used (with the CSP it was served with).
  `hiki-loader.js` registers only at `/`: anonymous link holders get no offline copy (accounts.md).
- **Updates** (docs/update-flow.md, since 26.12.5): a new build installs in the background while the old one runs,
  downloading only the files whose hash changed (sw.js's `hashes`; the others are copied from the running build's
  cache) and telling the pages its progress; the install fails (and is retried later) unless the server serves the page
  of that build to a signed-in browser. `hiki-loader.js` loads the app (hiki.js) only after deciding which build to
  start: at a start it asks for a new sw.js first and switches to a waiting (or just-downloaded) build **before the old
  one loads** (one 3 KB page reload behind the loading screen), so a deploy reaches a browser at its **next start**. A
  running tab notices a deploy through the sync socket's hello (`webBuild` changed), an hourly check and being shown
  again; once the new build waits it shows "A new version of Hiki is ready · Reload" (ignored: it switches when next
  hidden). A first visit waits for the install, so every file is downloaded once. Also:
  - **Other open tabs** (they lose their worker when one tab switches) reload when they are **next hidden**, never
    while being looked at: the page asks the app first (`window.hikiPrepareReload`: flushes; not while a session opens
    or closes, or slot 1 is handed over), and an answer of "not safe" waits for the next time.
  - **Too old for the server** (sync stopped with "Update Hiki": 426 / `minOpsVersion`, or a feed too new): the app
    flushes until nothing is unwritten, then `window.hikiUpdateNow()` calls `registration.update()`, tells the new
    worker to `skipWaiting` and reloads once it controls the page: **one step**, no manual reloads. Safe because sync is
    stopped and the outbox is in OPFS. At most once per 10 minutes per tab (sessionStorage), so a server whose build
    can't install doesn't reload a tab in a loop; then the "Update Hiki" message stays.
  - **A tab waiting to reload still runs the old build**, and its code may load files late (another font theme, the
    emoji font, a lazy chunk; the bundle's names aren't content-hashed, so the new build's file under the same name
    would be the wrong one). Activation therefore keeps the previous build's cache for every client (tab or worker)
    alive at that moment and serves those clients from it (`legacy` in the `hiki-meta` cache, since the worker can be
    stopped any time; a client already on an even older build keeps that one). Once none of a cache's clients is left
    (checked at most every 10 s, on file requests) the cache is deleted. A file the old cache never held (a lazy file)
    comes from the server.
  - **Lazy files** (`lazyFiles` in `sw.js`: the colour emoji font, ≈ 2 MB, ui-settings.md "Fallbacks") are not
    precached at install; the build's cache takes them on first use.
  - A tab reloaded while hidden gets no frames until shown: the start's backstops ("Hiki couldn't start": 30 s for
    fonts, 60 s in all) count only visible time.
  - Verified 2026-11-28 (release build, headless Chromium, the web directory swapped under a running server): a new
    tab switched to the new build and reloaded once, the visible tabs stayed, a hidden one reloaded; with every API
    call answered 426, the tabs updated to the next build in one reload each and stayed there (no loop).
- **Development server:** network-first; the cache is only the offline fallback.
- **Icons** are rendered from `app/src/wasmJsMain/resources/icons/*.svg`; after changing them, run in that directory:
  `rsvg-convert -w 192 icon.svg -o icon-192.png && rsvg-convert -w 512 icon.svg -o icon-512.png && rsvg-convert -w 512 icon-maskable.svg -o icon-maskable-512.png && rsvg-convert -w 180 icon-maskable.svg -o apple-touch-icon.png`
- **Test it:** `HIKI_WEB_DIR=$PWD/app/build/dist/wasmJs/productionExecutable ./gradlew :server:runJvm`, sign in, wait
  for the app, stop the server, reload: the app opens with its pages; edit; start the server and sign in again: the
  edit reaches the server.

## 9. Verify the deployment

Run from your own machine unless marked **(on the VPS)**. `H=https://hiki.example.com`.

| # | Check | Command | Expect |
|---|---|---|---|
| 1 | https only | `curl -sI http://hiki.example.com/ \| head -1` | `301` or `308` to https |
| 2 | Headers on every answer | `curl -sI $H/api/v1/health` | `strict-transport-security: max-age=31536000` (once), `x-content-type-options: nosniff`, `cache-control: no-store`, `x-frame-options: DENY`, `content-security-policy: default-src 'none'; frame-ancestors 'none'; sandbox`, `referrer-policy: same-origin`, no `server:` version |
| 3 | Health | `curl -s $H/api/v1/health` | `"mode":"hosted"`, `"setupRequired":false` after setup |
| 4 | Server not reachable directly | `nc -vz -w3 <public-ip> 8090` and **(on the VPS)** `ss -ltnp \| grep 8090` | refused or filtered; listening on `127.0.0.1:8090` only |
| 5 | Host check | **(on the VPS)** `curl -s -H 'Host: evil.example' http://127.0.0.1:8090/api/v1/health` | `{"error":"forbiddenHost",…}` |
| 6 | Origin check | `curl -s -X POST -H 'Origin: https://evil.example' -H 'Content-Type: application/json' -d '{}' $H/api/v1/workspaces` | `{"error":"forbiddenOrigin",…}` (403) |
| 7 | Body limit | `head -c 20000000 /dev/zero \| curl -s -o /dev/null -w '%{http_code}\n' -H 'Content-Type: application/json' --data-binary @- $H/api/v1/workspaces` | `413` |
| 8 | WebSocket through the proxy | `curl -s -o /dev/null -w '%{http_code}\n' --http1.1 -H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' -H 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==' -H "Origin: $H" --max-time 3 $H/api/v1/sync` | `101` (the server closes it after 5 s without a credential) |
| 9 | Per-client rate limit (proves `HIKI_TRUSTED_PROXIES`) | the script below from your machine, then sign in from another network (a phone on mobile data) | your machine gets `429` from the 11th attempt; the other network still signs in. If the other network is refused too, `X-Forwarded-For` isn't believed |
| 10 | Cookie flags | sign in with a browser, devtools → Application → Cookies | `__Host-hiki_session`: `Secure`, `HttpOnly`, `SameSite=Lax`, `Path=/` |
| 11 | Data directory | **(on the VPS)** `sudo stat -c '%a %U %n' /var/lib/hiki /var/lib/hiki/server-secret.key /var/lib/hiki/accounts.db` | `700 hiki`, `600 hiki`, `600 hiki` |
| 12 | Sandbox | **(on the VPS)** `systemd-analyze security hiki.service` | exposure ≤ 2 ("OK") |
| 13 | No tokens in logs | **(on the VPS)** `sudo grep -E '/(reset\|invite\|s)/[A-Za-z0-9_-]{20,}' /var/log/caddy/hiki.log /var/log/nginx/hiki.access.log; sudo journalctl -u hiki \| grep -cE '/(reset\|invite\|s)/[A-Za-z0-9_-]{20,}'` | nothing, `0` |
| 14 | TLS | `curl -svI $H 2>&1 \| grep -E 'SSL connection\|expire'`, optionally an external TLS test | TLS 1.2/1.3, a valid certificate |
| 15 | The web app's CSP (D3) | `curl -sI $H/hiki.js \| grep -i -e content-security-policy -e cross-origin`; then sign in with a browser, open the app, devtools → Console | the policy of §10 with `connect-src 'self' wss://hiki.example.com`, once (the proxy adds none); `cross-origin-opener-policy: same-origin`, `cross-origin-resource-policy: same-origin`, **no** `cross-origin-embedder-policy`; no CSP or Trusted Types error in the console |
| 16 | The web app starts | sign in with a browser and open `$H/` | the workspace (sidebar and page), not a blank page. If it shows "Hiki couldn't start its database", the console names the cause; "Hiki needs a secure connection" means the page isn't https |

Rate-limit script for check 9 (it fetches the form's CSRF token like a browser does):

```sh
H=https://hiki.example.com; jar=$(mktemp)
for i in $(seq 1 12); do
  csrf=$(curl -s -c "$jar" -b "$jar" "$H/login" | grep -o 'name="csrf" value="[^"]*"' | head -1 | cut -d'"' -f4)
  curl -s -o /dev/null -w "%{http_code} " -c "$jar" -b "$jar" -H "Origin: $H" \
       --data-urlencode "username=nobody-$i" --data-urlencode "password=wrong-password-$i" --data-urlencode "csrf=$csrf" "$H/login"
done; echo; rm -f "$jar"
# expect: 401 ×10, then 429 429
```

## 10. Security review (2026-11-17)

An audit of the server on branch `real-app` at 71a67d8: a review of the code against A35's threats and the rest of the
list below, and dynamic tests against local servers (JVM and linuxX64, temporary data directories, public origin
`https://hiki.test` over plain http with `HIKI_TRUSTED_PROXIES=127.0.0.1` simulating the proxy; no TLS proxy was
available on the test machine). Everything ran on localhost.

### Findings

| ID | Severity | Area | Finding | Status |
|---|---|---|---|---|
| S1 | **Critical** | JSON parsing | A push whose JSON nests 10,000 levels (20 KB) **crashed the linuxX64 server** (SIGSEGV: kotlinx.serialization recurses, and a native stack overflow is fatal). Any signed-in user could do it, and with open sign-up anyone. The JVM survived (StackOverflowError → 500). | **Fixed**: `JsonLimits.exceedsJsonDepth` (64 levels) before every untrusted decode: pushes, the account and workspace JSON APIs, socket messages and the socket's credential message, the local debug API. |
| S2 | High | Request limits, CSRF | Any request carrying an `Upgrade` header counted as a WebSocket handshake: **the 1 MB body limit was lifted** (an anonymous `POST /login` with 64 MB was read whole; native RSS peak +230 MB, so a few in parallel exhaust memory), and the Origin rule skipped requests without `Origin` even with a session cookie (not exploitable from a browser, which can't set `Upgrade`). | **Fixed**: only `GET` + `Upgrade: websocket` is a handshake, and only the socket path is exempt from the body limit. |
| S3 | Medium | Headers | JSON answers, errors, `/health` and 404s had no `nosniff`, no CSP or `frame-ancestors`, no `Cache-Control` (JSON 401/404 errors, health), no `Referrer-Policy`, `Permissions-Policy`, CORP or COOP; HSTS only if the proxy added it. | **Fixed**: `ResponseHardening` fills them in on every response (routes keep their stricter ones); HSTS from the server when the origin is https. |
| S4 | Medium | Images (memory safety) | The square-crop bounds check added `x + size` in 32-bit `Int` (Kotlin) and `int` (C): values near 2³¹ overflow and pass. The C side's overflow is undefined behaviour; on this build it happened to refuse, but it could read out of bounds of the decoded image (a crash, or other heap memory scaled into a served icon). | **Fixed**: `SquareCrop.fitsIn` in `Long`; `long long` in `hiki_image.c`. **Obsolete since D1** (2026-11-18): the server takes no crop and has no C decoder; the clients crop. |
| S5 | High | Images (DoS) | Decompression bombs inside the limits: a 62 KB PNG of 8000 × 8000 made the native server allocate ~300 MB, four in parallel 1.26 GB peak. Every signed-in user is Admin of their personal workspace and may upload its icon. | **Fixed**: at most 16.8 megapixels (4096²), checked from the header in Kotlin and again with the decoders' own `stbi_info`/`WebPGetInfo` in C before they allocate; one decode at a time server-wide. Re-test: refused, no memory growth. **Superseded by D1** (2026-11-18): the server decodes nothing; an upload is 262,156 bytes of fixed size, refused from its 12-byte header, and the apps check the 4096² budget from the file's header before their own decoder runs. |
| S6 | Medium | Errors, logging | Unhandled exceptions answered 500 **with the exception's message, which quoted the request body** (`Wrong HEX escape: %zz, in password=…`), and Ktor logged `Unhandled: POST - /reset/<token>`: **one-time tokens in the log** (against A6), plus the message (a malformed login form would log the password). A truncated multipart body was a 500. | **Fixed**: one handler answers a constant `{"error":…}` (400 for malformed requests, 413/415/404, else 500 `internal`), logs the method and the path with tokens redacted, and the exception only for real 500s. |
| S7 | Medium | Sockets (DoS) | Sockets waiting for their first-message credential (up to 5 s) weren't counted: 600 from one address were accepted. | **Fixed**: at most 8 per client network and 128 server-wide; more are closed at once (`TRY_AGAIN_LATER`). Re-test: 8 waiting, 592 closed. |
| S8 | Low | Files at rest | The data directory was made 0700 only when the server created it; an existing directory (made by hand or a package as 0755) left `accounts.db` and the workspaces, created with the process umask, readable by every local user. Secret files restored with a looser mode stayed so. | **Fixed**: 0700 on every start (best effort), `server-secret.key` and `server-token` back to 0600 when read; `UMask=0077` in the unit. |
| S9 | Low | Workspaces (DoS) | No limit on workspaces per user (A35 lists 20): each is a file, and following many from sockets fills the 32 open slots (503 `busy` for everyone). | **Fixed**: 20 owned workspaces per user, then 409 `notPossible`. |
| S10 | Low | Accounts (DoS) | Expired `/login/app` requests (anyone may open one, 10 a minute per network) were never deleted. | **Fixed**: removed by the hourly maintenance. |
| D1 | High | Images (native C) | The native server decoded untrusted PNG/JPEG with **stb_image**, whose own documentation says it isn't hardened against malicious files, and WebP with libwebp, in the server process. Any signed-in user reached it. S4/S5 closed the known paths, the sandbox limited the damage, but a memory-safety bug in the decoder was code execution as `hiki`. | **Fixed** (2026-11-18, option (d)): the clients decode and scale; the server checks a fixed raw-pixel format and writes its own PNG; stb, libwebp and TwelveMonkeys are gone. "Images without a decoder (D1)" below. |
| D2 | Medium | DoS limits | A35's other limits weren't built: pushes (600 operations a minute per session), feeds (one full diff per session, four server-wide, 60 incremental a minute per replica), access commands (120 a minute), storage (1 GB per workspace). A signed-in user could push 100 operations per request without pause, filling the disk and the writer. | **Fixed** (2026-11-18, M8.10): all of them, as token buckets per session, replica and user and a fair line for full diffs (429 `rateLimited` + `Retry-After`), and a storage quota per workspace (413 `quotaExceeded`; admins see usage and set the default and per-workspace quotas in `/admin/storage`); configurable, §2 "DoS limits". The apps honour `Retry-After` (no backoff, not shown as offline) and keep changes on the device when a workspace is full. **Amended 2026-11-18** (the user's decisions): a **Storage limits** switch (`/admin/storage`, `HIKI_STORAGE_LIMITS`) and **No limit** per workspace; a full workspace still takes deletes up to a 1 % grace (§2 "When a workspace is full"), and the apps push them ahead of waiting changes where safe. |
| D3 | Medium | Web app CSP | The web app's `index.html` had no CSP of its own (G14); the server added only `frame-ancestors 'none'` to it. | **Fixed** (2026-11-17): the full policy on the page and every bundle file, Trusted Types, SRI; verified in Chromium with no violation ("The web app's CSP (D3)" below). |
| D4 | Low | Sign-in | The per-account delay (A4: no lockout, 1 minute up to 1 hour after 5 failures) lets anyone who knows a username delay that user's password sign-ins; existing sessions and app tokens keep working. | Accepted (designed; A4 chose delay over lockout). |
| D5 | Low | Setup | The setup link is printed to standard output (the journal) at every start until setup is done. | Accepted: finish setup right after the first start (§6). |
| D6 | Info | Disclosure | `/api/v1/health` tells anyone the exact version and platform; the apps need it before signing in. | Accepted. |
| D7 | Info | Dependencies | Pinned: Ktor 3.6.1, kotlinx.serialization 1.11.0, coroutines 1.11.0, SQLite 3.54.1, libsodium 1.0.22, Bouncy Castle 1.87, Tink 1.24.0, slf4j 2.0.20 (libwebp, stb and TwelveMonkeys left with D1). No CVE is known to the reviewer for these, but they postdate the reviewer's knowledge, so this could not be checked against current advisories; no scanner was downloaded. | **Listed**, with the scan procedure, in "Dependencies (D7)" below: run it before going live and on every update. |

### Checked and holding (no change needed)

- **Sessions:** secrets hashed (SHA-256) at rest; `__Host-` cookie with `Secure`, `HttpOnly`, `SameSite=Lax`, `Path=/`; a
  fresh session at every sign-in and after 2FA (no fixation); logout revokes on the server (a logged-out cookie is
  refused, tested live); idle and absolute expiry (12 h idle for admins); app-token rotation with a 60 s grace and theft
  detection; revocation closes sockets at once; the cache can't outlive a revocation by more than 60 s, and only for
  CLI revocations.
- **CSRF and Origin:** every HTML form carries a token (session synchronizer token, or the HMAC'd `SameSite=Strict`
  cookie before sign-in, so login CSRF fails); JSON routes need `Content-Type: application/json` (no simple
  cross-site request); `Origin` is required on cookie writes and socket upgrades; no CORS headers anywhere. Live: missing
  token, wrong token, foreign `Origin`, `Origin: null` → 403; `text/plain` → 415.
- **Rate limiting and enumeration:** 10 attempts a minute and 100 an hour per network on every credential path;
  `X-Forwarded-For` only from trusted proxies (right-most untrusted hop); one Argon2id on every refusal path; the same
  answer for unknown users and wrong passwords.
- **Passwords and TOTP:** Argon2id (m = 19 MiB, t = 2), at most 2 at once and 20 waiting; TOTP secrets sealed with
  XChaCha20-Poly1305 under a key derived from `server-secret.key`; ±1 step with replay refusal; recovery codes hashed,
  single use; 2FA changes need a password entry in the last 10 minutes.
- **One-time links:** 32 random bytes, stored as SHA-256, used by one conditional `UPDATE`; reset links 24 h, invites 7
  days (30 at most), setup links replaced at every start until used.
- **App sign-in:** PKCE `S256` only, verifier length and alphabet checked, exactly three callbacks (loopback
  `127.0.0.1`/`[::1]` with a port, the App Link on this origin, `io.hiki:/callback`); codes live 60 s and burn on the
  first attempt. Live: `https://evil…`, `127.0.0.1.evil…`, `localhost`, `/callback/../x`, other schemes → 400.
- **Open redirects:** `next` must be a same-origin path (`/`, not `//`, no backslash, no control characters). Live:
  `//evil`, `/\evil`, `https://evil`, encoded tabs, `javascript:` → stay on this server.
- **Authorization and isolation:** every `/api/v1/w/{id}/…` route goes through `Workspaces.open` (404 for anyone not
  listed); the existing suites enumerate every route from the routing tree (`WorkspaceIsolationLeakTest`), plus the
  canary, noninterference, revocation and session suites. Live IDOR attempts by a second user on the first user's
  workspace, members, icon, feed, push, health, people and sessions → 404.
- **Injection:** SQL is parameterized everywhere (the only interpolations are constant fragments); the served pages
  escape by construction (`Html`); CR/LF in `next`, `login_hint`, `device`, `state` never reach a header (live).
- **Static files and paths:** web app files resolve segment by segment (no `.`, `..`, hidden files, separators, NUL);
  live traversal attempts (`..`, `%2e%2e`, `%2f`, backslashes, NUL) found nothing; workspace files are addressed only by
  validated ids.
- **Uploads:** type from magic bytes only, SVG refused, polyglots (trailing data) and animated WebP refused, output
  always our own re-encoded 256 × 256 PNG, served with `nosniff`.
- **Slow clients:** the CIO engine dropped 400 half-open requests within 37 s while still answering others; the proxy's
  header timeout (nginx) does it sooner.
- **Logging:** the server logs no secrets; session tokens and passwords never appear; paths with tokens are redacted
  (S6); proxies must redact theirs (§4).

### Decisions needed

- **D1, image decoding on the native server.** Options were: (a) keep stb_image + libwebp in-process with S4/S5's
  limits, the sandbox and a fuzzing harness; (b) decode in a short-lived child process with seccomp and a memory limit;
  (c) replace stb_image with libpng + libjpeg-turbo; (d) decode icons on the client and upload only a 256 × 256 RGBA
  bitmap the server re-encodes. **Decided and built** (2026-11-18): (d), below.
- **D2, the remaining DoS limits.** Decided (build them) and built 2026-11-18 (M8.10): §2 "DoS limits and the storage
  quota" for the configuration; tests in "Fixes and their tests".
- **D3, the web app's CSP.** Decided and built (2026-11-17): "The web app's CSP (D3)" below.

### Fixes and their tests

All in `server/` on this branch; each finding has a regression test:

- `src/commonTest/…/security/HardeningTest.kt` (JVM **and** linuxX64): JSON depth (S1: a 10,000- and 200,000-level push
  answers 400 and the native server lives on), headers on every kind of answer (S3), constant error bodies and
  redaction (S6), no image decoded on the server and the clients' pixel budget (D1, replacing S4/S5's tests), the
  pending-socket cap (S7), 20 workspaces (S9), expired app requests (S10).
- `src/commonTest/…/images/IconUploadTest.kt` and `…/accounts/WorkspaceIconUploadTest.kt` (JVM and linuxX64), with
  `src/jvmTest/…/images/PngWriterTest.kt`, `…/accounts/ServerIconTest.kt`, `…/access/WorkspaceIconTest.kt` (D1): the
  upload format's refusals (image files posted as they are, SVG, wrong magic, malformed and oversized headers, truncated
  pixels, polyglots), the stored PNG (only IHDR, IDAT, IEND, valid CRCs, every pixel back exactly through the JDK's
  decoder), the served headers; `app/src/jvmTest/…/identity/IconPreparationTest.kt`: the app's header check, decoding,
  EXIF orientation (all eight), crop and scaling, straight alpha.
- `src/commonTest/…/security/JsonFuzzTest.kt` (JVM and linuxX64): a seeded property-based fuzz of six JSON endpoints
  (360 mutated bodies: structure flips, cuts, repeats, deep nesting, huge numbers, odd Unicode): never a 5xx, never an
  exception's text, the server answers afterwards.
- `src/jvmTest/…/security/RouteHardeningTest.kt`: every route **enumerated from the routing tree**, anonymous and signed
  in, carries the baseline headers, is never cacheable by a shared cache (only the hashed static files and the public
  server image are), never answers 5xx or an exception; no HSTS in local mode; deep and fuzzed socket messages (S1); the
  `Upgrade` header over a raw socket against the real CIO engine (S2); data directory and secret file modes (S8).
- `src/commonTest/…/WebAppRoutesTest.kt` (D3): the page and the bundle files carry the exact policy (never
  `'unsafe-inline'`, `'unsafe-eval'`, `blob:`, `data:` or `*`); the socket origin can't inject a directive.
- `src/commonTest/…/accounts/AccountRoutesTest.kt` and `src/jvmTest/…/access/HostedClientEndToEndTest.kt` (gap G-W1,
  accounts.md): a web request pinned to another user than its cookie's is refused (401 `sessionRevoked`, reason
  `anotherAccount`) and never served; the real client stack's push is refused and never applied, and its socket is told
  the session ended.
- D2 (2026-11-18): `src/commonTest/…/security/DosLimitsTest.kt` (JVM and linuxX64: a push's operations against the
  session's bucket, `Retry-After` and the refill, incremental feeds per replica, a tampered cursor counted as a full
  diff, the full-diff line per session and server-wide, access commands per user with reads and pushes free, the
  configuration, `HIKI_STORAGE_LIMITS`, a constant 429 body); `src/commonTest/…/security/StorageQuotaTest.kt` (pushes
  and icon uploads of a full workspace refused with a constant 413 body, deletes still accepted alone but not mixed with
  growth, restores and renames refused, deletes refused too past the grace, the limit switch off accepting everything
  and the switch's undoable admin setting, a workspace's own quota and No limit over the default, 404 before any quota
  for a foreign workspace, the admin panel's usage and both quota forms, refused input); core
  `FullWorkspaceRulesTest`; `RouteHardeningTest` enumerates
  every JSON write from the routing tree and checks each is under the access-command limit unless listed with its own
  reason; `storage/…/HttpSyncTransportErrorsTest.kt` and `server/…/sync/SyncClientTest.kt` (the client honours
  `Retry-After`, lets the feed confirm what got through so nothing is pushed twice, keeps changes on a full workspace and
  still receives the server's; `aFullWorkspaceStillGetsTheDeletesThatCanSafelyGoFirst`: leading deletes pushed alone,
  a delete moved ahead of unrelated refused changes but not past work in its page's subtree or on its block's page,
  nothing out of order, the same end state on both devices once there is room).

### RAM (A37, measured 2026-11-18)

`server/scripts/measure-ram.mjs <hiki-server.kexe>` (Node ≥ 22, Linux): starts the native release server in local mode
on a fresh data directory and samples its RSS (`/proc/<pid>/status` `VmRSS` every 50 ms; `VmHWM` at the end). A
simulated session is one device: it opens the sync socket (token, subscribed to the workspace), fetches a full feed and
pushes 5 operations; sessions stay connected as more join. The large workspace is 10,000 pages and 20,000 blocks pushed
in batches of 100, then streamed as 10 full feeds at once (local mode has no limits; a hosted server streams at most 4
at once). One run on the development machine (x86-64, Linux 7.3, release build of this branch):

| State | RSS |
|---|---|
| Idle after start | 17.8 MB |
| 1 session | 21.8 MB |
| 10 sessions | 38.6 MB |
| 50 sessions (50 open sockets) | peak 50.2 MB, settled 44.5 MB |
| Large workspace: while pushing 30,000 rows | peak 108.7 MB |
| 10 full feeds at once (7.6 MB of NDJSON each) | peak 167.7 MB |
| 10 s later | 128.4 MB (high-water mark 173 MB) |

Workspace file of the large workspace: 63.7 MB. Well under the unit's `MemoryMax=512M`; the default caps (4 full diffs,
32 open workspaces, 300 sockets) bound the rest.

### The web app's CSP (D3)

`WebAppPolicy` (server, `WebAppRoutes.kt`) on `index.html`; the bundle's other files (`.js`, `.wasm`, fonts) get the same
without the Trusted Types directives (SQLite's workers run under their own script's policy, and `importScripts` there
can't use the page's policy). Proxies must not add or replace `Content-Security-Policy`.

```
default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; connect-src 'self' wss://hiki.example.com;
img-src 'self' blob:; style-src 'self' 'sha256-Hm/tualSbYtFIS/krGDX1T6/lqsNMaVM5uCgDTlC8o4='; font-src 'self';
object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none';
require-trusted-types-for 'script'; trusted-types default
```

| Directive | Why |
|---|---|
| `default-src 'self'` | Anything not named below: this origin only. |
| `script-src 'self' 'wasm-unsafe-eval'` | The bundle's own files; no inline script, no JS `eval`. `'wasm-unsafe-eval'` is **required**: the Kotlin/Wasm loader, Skiko and SQLite compile their modules with `WebAssembly.instantiateStreaming`, which is blocked without it. It allows compiling WebAssembly, not `eval`. |
| `worker-src 'self'` | SQLite's OPFS workers are the bundle's own scripts; no `blob:` workers. |
| `connect-src 'self' wss://<host>` | `fetch` of the API, the `.wasm` modules and the fonts, and the sync socket (CSP3 browsers count same-host `wss:` as `'self'`; the explicit origin covers older ones). From `HIKI_PUBLIC_ORIGIN`; local mode uses the checked `Host`. |
| `img-src 'self' blob:` | The favicon; the app draws everything else on its canvas (icons are decoded in wasm), except an SVG with text, which the browser's SVG renderer draws from a `blob:` of its bytes (images.md §9.1; an SVG image runs no script and loads nothing else). |
| `style-src 'self' 'sha256-…'` | `hiki.css`, plus the one `<style>` Compose writes into its shadow root, allowed by the hash of its fixed text instead of `'unsafe-inline'`. Compose's `style` attributes are set through CSSOM, which CSP doesn't restrict. `:app:wasmJsVerifyDistribution` fails the build if a Compose update changes that text. |
| `font-src 'self'` | Nothing uses CSS fonts today (Skiko fetches them); kept to this origin. |
| `object-src 'none'`, `base-uri 'none'` | No plugins; no `<base>` to redirect relative script URLs. |
| `form-action 'self'`, `frame-ancestors 'none'` | Forms only to this server; never framed (also `X-Frame-Options: DENY`). |
| `require-trusted-types-for 'script'; trusted-types default` | DOM XSS sinks take only Trusted Types. The bundle sets only script URLs (webpack's chunk loader, `new Worker`); `trusted-types.js`, loaded first, defines the one `default` policy: same-origin script URLs pass, anything else throws, and it has no HTML or script factory, so `innerHTML` and friends always throw. |

`index.html` has no inline style or script any more (`hiki.css`, `browser-check.js`, `trusted-types.js`), and the
production build adds **Subresource Integrity** (`integrity="sha384-…"`) to its four tags, so a page and a bundle from
different builds (a half-finished update) refuse to run together. webpack's own chunks (SQLite) load without SRI, under
`'self'`.

**No cross-origin isolation (COOP/COEP).** Every response carries `Cross-Origin-Opener-Policy: same-origin` and
`Cross-Origin-Resource-Policy: same-origin` (`ResponseHardening`), and deliberately **no**
`Cross-Origin-Embedder-Policy`: so `crossOriginIsolated` is false and there is no `SharedArrayBuffer`, which the web app
doesn't need. Its SQLite stores databases with the OPFS **SAH-pool** VFS (`storage/web-worker/worker.js`), which works
without SharedArrayBuffer; only the `opfs` VFS would need isolation. `WebAppRoutesTest.theWebAppRunsWithoutCrossOriginIsolation`
pins these headers on the page and on the worker's script.

**Secure context.** OPFS and `crypto.subtle` exist only in a secure context (https, or `localhost` on the same
computer). `browser-check.js` runs first; over plain http (`http://192.168.…`) or in a browser without WebAssembly,
Workers or OPFS it shows a plain-HTML notice ("Hiki needs a secure connection. Open it over https, or on this computer
at localhost.") and the app doesn't start, instead of a blank page.

**The blank web app (2026-11-17).** Served by a hosted server, the app stayed blank after signing in (worker `322.js`
loaded, nothing rendered, no console message in the page). Not the CSP, Trusted Types or COEP: the bundled SQLite worker
was the copy yarn had installed in `build/wasm/node_modules/hiki-sqlite-worker` before M8.4b (a `file:` package is
copied once and never refreshed), without the worker's `hikiFileNames` command. The start's first file listing was
refused (`Invalid request, unknown command: 'hikiFileNames'`), the exception escaped `prepareWebStart` uncaught, and
Compose showed nothing. Fixed: every webpack run refreshes the installed worker from `storage/web-worker` (which is now
an input of the webpack tasks), and `:app:wasmJsVerifyDistribution` fails if the shipped worker lacks a command of the
source's. The app no longer stays blank when its start fails: the worker must answer a `hikiPing` within 30 s, its
errors go to the page's console, and a failed start shows "Hiki couldn't start" (or "Hiki couldn't start its database")
with **Try again**.

**Verified** (2026-11-17) in headless Chromium 157 over the DevTools protocol, against a hosted JVM server
(`HIKI_PUBLIC_ORIGIN=http://127.0.0.1:18790`, the fresh `wasmJsBrowserDistribution`), recording console messages, CSP
issues and `securitypolicyviolation` events of the page **and its workers**: setup of the first admin (three steps, with
the step motion), the app (`/me`, `/workspaces`, the feed, the socket, the OPFS database), a new page with its title
typed (pushes accepted, synced), sign out on `/account`, sign in on `/login`, the app again: **no CSP or Trusted Types
violation**. Probes: `innerHTML` throws (`TypeError`: Trusted Types enforced); a cross-origin script URL is refused by
the default policy. Found and fixed on the way: the served auth pages' step motion re-parsed `style` attributes through
`innerHTML` (18 `style-src-attr` violations between setup's first two steps); they travel as data and are set through
CSSOM now.

**Verified again** (2026-11-17, after the blank-app fix) in headless Chromium over the DevTools protocol (page and
worker targets: console, exceptions, CSP/Trusted Types issues, `securitypolicyviolation` events, network), against the
**native** release server and the **JVM** server, each hosted at `http://localhost:<port>` on a fresh data directory
with an admin from `hiki-server admin create-admin`: setup (password, skip 2FA, server step), the app renders the
workspace, a new page with its title typed (pushes accepted), then a second browser profile signs in on `/login` and
shows that page (synced through the server). Both: **0 CSP or Trusted Types reports**, no exception or error in the page
or the SQLite worker (only the favicon's 404 and Chromium's "Unrecognized feature: 'bluetooth'" Permissions-Policy
warning). Also checked: the bundle that showed the blank page (its stale worker) fails `wasmJsVerifyDistribution`'s
worker check; a worker that throws or never answers shows "Hiki couldn't start its database" with **Try again** (after
30 s for the silent one), and Try again opens the workspace once the worker works; an insecure origin
(`http://hiki.test`, mapped to 127.0.0.1) shows the secure-connection notice and doesn't start the app; a taken port is
one line and exit code 1 on both servers.

### Images without a decoder (D1)

Decided 2026-11-18 (option (d)): **the server never decodes an image file.** Every image upload (workspace icons, the
server image; there are no other image uploads: avatars are initials, organizations have no icon) is prepared by the
client and arrives as raw pixels in one fixed format; the server checks it without parsing anything and writes its own
PNG.

**The upload format** (`core/…/accounts/IconUploads.kt`, `IconUploadFormat`): the ASCII magic `HIKIRGBA`, width and
height as 16-bit big-endian numbers (always 256 × 256), then 256 × 256 × 4 bytes of straight-alpha RGBA, row by row:
exactly **262,156 bytes**, nothing before or after. `normalizeImage` (`server/…/images/ImageUploads.kt`) refuses, in this
order, more than 1 MB (`imageTooLarge`, read no further), anything starting like SVG/XML/HTML or gzip (`imageSvg`), a
missing magic (`imageNotPrepared` when the bytes are a PNG, JPEG, WebP or GIF file posted as it is, else
`imageUnsupportedType`), a header over 256 × 256 (`imageTooManyPixels`) or of any other size (`imageUndecodable`), and
any length but the exact one (`imageUndecodable`: a truncated upload, or a **polyglot** with bytes after the pixels).
Then `PngWriter` (pure Kotlin, the same code on the JVM and natively) writes IHDR (8-bit RGBA), one IDAT (per-row PNG
filters, our own deflate: LZ77 with fixed Huffman codes) and IEND; fully transparent pixels are written as transparent
black. Flat artwork compresses to a few KB; incompressible noise stays under 300 KB.

**Why this is safe without decoding:** the only untrusted input the server interprets is 12 header bytes at fixed
offsets and a length; every other byte is a pixel value, and every value is valid, so there is no parser to confuse and
no allocation an attacker can size (the pixel loops run 256 × 256 times, always). No C code touches the upload: the
stb_image/stb_image_write/stb_image_resize2 and libwebp builds and `hiki_image.c` are deleted from the native server, and
TwelveMonkeys from the JVM server. The stored and served bytes are the server's own PNG, never the upload: no metadata,
EXIF, text chunks, ICC profile or animation can pass, and an image decoder in another member's browser or app only ever
sees a well-formed PNG from our encoder. Pixels can still be chosen to spell anything, so the image routes are served so
they can never act as a document: `Content-Type: image/png`, `X-Content-Type-Options: nosniff`,
`Content-Security-Policy: default-src 'none'; sandbox` (opened directly, nothing runs and nothing loads),
`Content-Disposition: inline; filename="icon.png"` (`server-icon.png` for the server image), and the baseline headers
(CORP same-origin; the workspace icon is private-cached and served only to the workspace's members and guests).
The DoS budget of S5 is moot on the server (one fixed-size encode, no serialisation needed); the 4096² budget moved to
the clients, which check it from the file's header (`SourceImages.refusalOf`) before their own decoder runs.

**Clients:**
- **Apps** (desktop, Android, web): `WorkspaceGeneralPage` checks the picked file's header (1 MB, PNG/JPEG/WebP by magic
  bytes, no SVG, ≤ 8000 per side and ≤ 4096² pixels), decodes it with Compose's `decodeToImageBitmap` (Skia on the
  desktop and in the wasm web app, Android's `BitmapFactory` on Android), turns it upright by its EXIF orientation where
  the decoder doesn't (Skia does, Android doesn't), and `prepareIconUpload` (`app/…/identity/IconPreparation.kt`) draws
  the chosen square into a 256 × 256 bitmap (halving first while it is twice as large, so photos are averaged) and
  uploads its pixels. The picker UI and the crop slider are unchanged. The web app uses the same Skia path as the
  preview it already showed, not the browser's canvas.
- **Served pages** (setup step 3 and the admin panel's "Server image", where no app exists yet): their one first-party
  script, allowed by its SHA-256 in the CSP (`hiki.js`, `hiki-admin.js`), intercepts the form's submit, decodes the
  chosen file with the browser's own decoder (`<img>` from a `blob:` URL, EXIF applied by the browser), draws the crop
  square onto a canvas (halving steps, then `imageSmoothingQuality = 'high'`), reads `getImageData`, and replaces the
  file input's file with the `HIKIRGBA` bytes (`DataTransfer`) before the normal form post continues. **Without the
  script** (JavaScript off) the file is posted as it is and refused with "Your browser has to prepare the image: turn on
  JavaScript for this page and try again"; nothing else on those pages needs the script.

Trade-offs: a client can upload any pixels it likes (as it could upload any picture before); browsers with canvas
fingerprinting protection may add slight noise to the pixels; old app builds that sent the file itself get
`imageNotPrepared` (the apps and server ship together).

### Dependencies (D7)

Everything third-party that ships, by version, as pinned on this branch (no runtime downloads). Read on 2026-11-17 from
`gradle/libs.versions.toml`, `server/build.gradle.kts`, `storage/web-worker/package.json` and
`kotlin-js-store/wasm/yarn.lock`; rows marked *transitive* come through another dependency and are confirmed by step 1
of the scan below.

**Native server (C sources compiled in; every download checked against its SHA3-256 in `server/build.gradle.kts`):**

| Component | Version | Used for |
|---|---|---|
| SQLite (amalgamation) | 3.54.1 (`sqlite-amalgamation-3540100.zip`) | all databases |
| libsodium | 1.0.22 | Argon2id, XChaCha20-Poly1305, randomness |
| SQLiter (touchlab, via SQLDelight's native driver) | 1.3.3 (*transitive*) | SQLite bindings |
| libcurl / OpenSSL / nghttp2 (prebuilt static libraries inside Ktor's `ktor-client-curl-linuxx64` cinterop klib) | 8.20.0 / 3.6.3 / 1.69.0 (*transitive*) | Linux server: OAuth client metadata fetch (security updates come with a Ktor update) |

**Kotlin and JVM (`gradle/libs.versions.toml`):**

| Library | Version | Where |
|---|---|---|
| Kotlin (stdlib; compiler, serialization and Compose compiler plugins) | 2.4.21 | everywhere |
| kotlinx.coroutines (core, swing, test) | 1.11.0 | everywhere |
| kotlinx.serialization (json) | 1.11.0 | everywhere |
| Ktor (server core, CIO, websockets, content negotiation, body limit; client core, CIO, OkHttp, Js, websockets; Curl, WinHttp, Java for the server's metadata fetch) | 3.6.1 | server, clients |
| SQLDelight (runtime, native and sqlite drivers) | 2.4.1 | server |
| Bouncy Castle (`bcprov-jdk18on`) | 1.87 | JVM server: Argon2id |
| Google Tink | 1.24.0 | JVM server: XChaCha20-Poly1305 |
| SLF4J simple | 2.0.20 | server logging |
| Compose Multiplatform (runtime, foundation, ui, components-resources, ui-test) | 1.13.0-beta02 | apps, web |
| Compose Material3 | 1.13.0-beta02 | apps, web |
| Skiko (Compose's renderer) | 0.156.1 (*transitive*; the wasm runtime in the Gradle cache) | apps, web |
| androidx.sqlite (sqlite, async, bundled, web) | 2.7.1 | clients |
| androidx.activity (compose) | 1.13.0 | Android |
| kotlinx-browser | 0.5.0 | web |
| OkHttp / Okio | 5.5.1 / 3.18.2 (*transitive*, Ktor's OkHttp engine) | Android |
| Android Gradle Plugin; SDK | 9.5.1; compile and target 37, min 26 | build (Android) |
| Gradle | 9.8.2 (wrapper) | build |

**Web bundle (npm, `kotlin-js-store/wasm/yarn.lock`):** `@sqlite.org/sqlite-wasm` 3.54.1-build1 (shipped: SQLite in the
browser), `@js-joda/core` 3.2.0 and `ws` 8.20.1 (Kotlin's own tooling); webpack and its loaders are build-time only.

**The advisory scan, before going live and on every update** (on the build machine; nothing is downloaded on the
server):

1. **Resolve the full Gradle graph**: `./gradlew :server:dependencies --configuration jvmRuntimeClasspath >
   deps-server-jvm.txt`, and the same for `:app` (`jvmRuntimeClasspath`, `wasmJsRuntimeClasspath`) and `:androidApp`
   (`releaseRuntimeClasspath`). This lists every transitive version (the *transitive* rows above).
2. **OSV-Scanner** (Google; osv.dev's database): it reads `gradle.lockfile` and `yarn.lock`. Write the lockfiles from
   the resolved graph (locking is only on with the property, so normal builds are unaffected; the files are gitignored):
   `./gradlew --no-configuration-cache -Phiki.lockDependencies :core:dependencies :storage:dependencies
   :server:dependencies :app:dependencies :androidApp:dependencies --write-locks`, then `osv-scanner scan source -r .`
   covers the Gradle graph and `kotlin-js-store/wasm/yarn.lock`. Check each finding's configurations in the lockfile
   (`grep '<group>:<name>:<version>=' */gradle.lockfile`): build-tool configurations (e.g. `androidLintTool`) never
   ship. **Last scan, 2026-11-18** (OSV-Scanner 2.7.1): 7 findings, none in anything that ships: Bouncy Castle 1.80.2,
   Guava 33.4.0, Commons Lang 3.16.0 and HttpClient 4.5.6 only in `androidLintTool` (Android Lint at build time; the
   server's Bouncy Castle is 1.87, not flagged), and `ws` 8.20.1 in `yarn.lock` (Ktor's Node WebSocket client, not in the
   browser bundle).
3. **Or GitHub's dependency graph**: push the repository (private is fine), turn on the dependency graph and Dependabot
   alerts, and submit the Gradle graph with the `gradle/actions/dependency-submission` workflow (GitHub doesn't read
   Gradle builds by itself); `yarn.lock` is read directly.
4. **The C sources are in no lockfile**: check each by name and version on osv.dev, or list them in an
   `osv-scanner.toml`, and on their own advisories: SQLite (sqlite.org/cves.html), libsodium (jedisct1/libsodium's
   security advisories). (Image decoders: none on the server since D1; the apps decode with Skia and Android's
   platform decoder, covered by the Compose/Skiko and Android SDK rows.)
5. Anything found: update the pin (and its SHA3-256 for the C sources), rebuild, rerun the tests and §9.

### Go / no-go

**Go** for a small deployment of people you invite, with sign-up closed, once this branch is merged and the server runs
as described above (TLS proxy, loopback bind, `HIKI_TRUSTED_PROXIES`, the sandboxed unit, the firewall, backups) and the
checklist in §9 passes. The review's two conditions for **open sign-up** are met: D1 (the server decodes no images)
and D2 (pushes, feeds and access commands are rate-limited and each workspace has a storage quota) are fixed; opening
sign-up stays the operator's decision (A5).
