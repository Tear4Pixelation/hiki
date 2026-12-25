# Scheduler, reminders and scheduled checks — design

Status: **approved** ("mostly rec", 2026-12-04) and **S0–S3 built** (branch `worktree-agent-aa37e3400df2196f3`, see
§8). Mockup: `mockups/scheduler.html`.

**Q4 as decided by the user (overrides §2.6 and the ★ below):** a reminder chip shows as a reminder **only for the person
who set it**. Everyone else's app shows a plain date chip — no bell, no state.
Roadmap item "Scheduler & Scheduled Checks" (Discussion). The user's words: a way to say `/remind` with a date, which
needs a backend, and the same backend for system-side scheduled checks: old public links (especially ones with low
recent usage, which may need logging), maybe old unresolved comments, and more.

Three parts, one backend:

1. **A durable job table and runner** on the server (§3), shared by user jobs and system jobs.
2. **Reminders** (§2): `/remind` in a block inserts a date chip with a bell; the server fires it into the Inbox.
3. **Scheduled checks** (§4): daily system jobs that find things worth a look (unused public links, links without an
   expiry, guests about to be removed, …) and tell the link's creator in the Inbox and the Owners and Admins on a new
   admin page, **Checks**.

---

## 1. What exists (read from the code, 2026-12-03)

### Periodic work on the server

There is no scheduler; there are **five in-memory loops**, each idempotent, each recomputing from the database after a
restart. Nothing is lost by a crash, but nothing remembers "run at 09:00 on Friday" either.

| Loop | Where | Cadence | What |
|---|---|---|---|
| Compaction + maintenance | `HikiModule.kt` (`launch { … while (isActive) … delay(COMPACTION_INTERVAL) }`, `COMPACTION_INTERVAL = 1.hours`) | hourly, first run at startup | per open workspace `compact()` (RTC text log: `block.textDelta` kept 7 days, `HIKI_LOG_TEXT_RETENTION`, rtc-r5.md §4; operations 90 days / 1M), then `Accounts.maintenance()`, `guests.expireDue()` (remove-after dates, guest-accounts.md ★Q6), `guests.expireWithoutAccess()` (30 days without access) |
| `Accounts.maintenance()` | `accounts/Accounts.kt:229` | inside the hourly loop | deletes run-out login challenges, app codes/requests, ended sessions (90 days; link sessions sooner), OAuth leftovers, **audit events older than one year** (A34), then `links.purgeRevoked()` (**revoked links after 30 days**, `LinkLimits.REVOKED_RETENTION`) and `notifier.maintenance()` (Inbox retention: archived 90 d, read 180 d, unread 365 d) |
| Link expiry | `links/LinkService.kt` `runExpiryScheduler()` | sleeps until the next `expires_at` (≤ 1 h), woken by every link change | ends the expired link's anonymous sessions and re-judges its workspace. Remembers `handledUpTo` **in memory only** — the closest thing to a scheduler today, and the pattern §3 generalizes |
| Backups | `admin/backups/Backups.kt` `startScheduler()` | every 30 s checks "is today's backup due" (A33: daily 03:00 server time, keep 7 daily + 4 weekly) | backup, then retention. Has a `tick()` that tests call with a moved clock |
| Workspace sweeper, memory releaser, presence relay | `WorkspaceRegistry`, `MemoryReleaser`, `PresenceRegistry` | seconds to minutes | in-memory housekeeping, not durable work |

All take a `Clock` (`kotlin.time.Clock`, `clock.now()`), and the tests move it (`Backups.tick()`, `LinkService.wake()`).
There is **no time zone handling** anywhere in server, core or app code; the admin pages print server-local civil time
(`CivilTime.local`).

### Inbox and notifications

- `Notifier` seam (`server/notifications/Notifier.kt`): `notify(recipient, event)`, `retract(recipient?, sourceKey)`,
  `rekey(old, new)`, `notifyAgent(…)`. `InAppNotifier` is the only implementation; "email later behind the same
  interface" (notifications-api.md §9). Rows are upserted by `(recipient, sourceKey)`, so **repeating a call is
  harmless** — exactly the idempotency the scheduler needs.
- `NotificationKind` (core): MentionInComment, MentionInPage, CommentReply, CommentOnFollowedPage, ThreadResolved,
  PageShared, Invited, NewSignIn, ResetLinkCreated. **A stored row of an unknown kind is skipped when read**, so a new
  kind does not break older clients. notifications-api.md §9 already names "Reminders … a `Reminder` kind from a
  scheduler" as not-in-v1, and ui-inbox.md's Mentions filter says "(and Reminder, if ever)".
- Producers run **in the server's writer after the commit** (§1): "after any block text write … whose mention set
  changed". Page mentions are identified by the RTC char id of the link's `[` (`mentionId = <blockId>/<replica>@<clock>`,
  rtc-r5.md §3.5), and `rekey` keeps them across epoch resets. Reminders reuse this whole path (§2.3).
- Delivery filter (§4): never the actor, person accounts only, View on the page, mutes; again at read time (§5).
  `InAppNotifier.withinRate` limits items per recipient. `pagesPurged()` drops items of purged pages.
- The Inbox lives in `accounts.db` (`notifications`, `inbox_versions`, `notification_tombstones`, `page_follows`,
  `thread_mutes`) and reaches open apps over the socket (`{"me":{"inboxChanged":…}}`). **Hosted mode only**: local mode
  (the desktop's in-process server, 127.0.0.1:18741) runs with `accounts = null`, so no inbox there.
- MCP agents have their own inbox (§10: replies and resolutions in their threads), read via `read_inbox`.

### Delivery channels outside the app

- **None.** No email (no SMTP code), no Web Push (the web app has a service worker, `sw.js`, for the offline app only;
  no `PushManager`), no desktop OS notifications (no `Tray`/`TrayState` in `app/jvmMain`), no Android notifications.
- Crypto on the native server is libsodium (no P-256), on the JVM Bouncy Castle: relevant for Web Push (§5, hard part 3).

### Editor, dates, links

- Slash menu (editor.md §9): *Basic blocks*, *Lists*, *Insert* (Divider, Page, Link to page), aliases, fuzzy match.
- Inline links of the form `[label](hiki:…)`: page links, and `@mentions` as `[@Anna Novak](hiki:user/<uuid>)`
  (comments.md §6): valid CommonMark, label re-rendered from live data, `MarkdownExport` writes plain text.
- **No date mentions.** Properties have `date` (`YYYY-MM-DD`) and a proposed `dateTime` (UTC instant; "time zones are a
  UI question", properties.md).
- Share links (`links` in `accounts.db`): `created_by`, `created_at`, `expires_at`, `audience` (Anyone / SignedIn /
  Members / Admins), `revoked_at`, and **`last_used_at`**, written by `ShareLinks.recordUse()` at most once a minute per
  link (`LAST_USED_RESOLUTION`). No usage counts.
- Admin: `/admin` has two kinds of viewer (ui-admin-merged.md): the **admin account** (server sections; never reads
  content) and **organization Owners and Admins** (Overview · People · Content: Workspaces, Share links · Access ·
  Organization: Settings, Audit log). Org settings already hold "Allow public links" and a server-wide "Revoke all
  public links" (`/admin/links/revoke-public`). The Agents page already filters "Not used in 30 days" / "Keys
  expiring" on the fly. Rail items can carry badges (`frame.badges`).

---

## 2. Reminders

### 2.1 What the user does

1. Types `/remind` (aliases `reminder`, `alarm`, `@remind`) in any block → the slash menu's *Insert* group shows
   **Reminder** (`alarm`) and **Date** (`calendar_today`).
2. **Reminder** opens the **Remind me** popover at the caret (mockup "Editor → Picker"):
   - A text field, focused, placeholder "e.g. tomorrow 15, the 25th, fri 9:30", with the parsed result shown under the
     field ("Fri 5 Dec, 09:00"); Enter accepts. The parser (`DateTextParser`, 2026-12-23) reads English dates, times and
     spans in any order, without "in", "on" or "at": "15 tomorrow", "the 25th at 11", "25 dec", "two days", "an hour and
     a half". Hours are 24-hour ("11" is 11:00, "3" is 03:00) unless am, pm or a part of the day says otherwise; days come
     before months ("5/6" is 5 June). A number alone is an hour up to 23, a day from 24; "11th" and "the 11" are days. One
     unknown word or a contradiction ("thu 25 dec") gives no result instead of a guess.
   - **Presets** as menu items with the resolved time as trailing text: *Later today* (now + 3 h, rounded up to the
     hour; hidden after 21:00) · *Tomorrow* 09:00 · *Next week* (Monday 09:00) · *Pick a date and time…*.
   - *Pick a date and time…* swaps the presets for an **M3 docked date picker** (month grid) and an **M3 time input**
     (hour : minute fields, 24 h or AM/PM per locale), plus "All day" (fires at the user's default reminder time, 09:00).
   - Footer: the time zone, bodySmall `onSurfaceVariant`: "Times in Europe/Berlin (your device)".
   - Phone: the same content in a modal bottom sheet.
3. Accepting inserts a **reminder chip** in the text: `alarm` icon + "Fri 5 Dec, 09:00". Clicking the chip opens the
   same popover (with Remove reminder / Remove).
4. At the time, the reminder arrives (§2.5); the chip changes state.

`/date` inserts the same chip **without** the bell (a plain date mention); the popover has a "Remind me" switch, so a
date can become a reminder and back. Recommendation ★: one chip type for both (Notion's model), see Q1.

### 2.2 Stored as what

**Recommended ★ (A): an inline date chip in the Markdown**, like a mention:

```
[⏰ 5 Dec 2026, 09:00](hiki:date/2026-12-05T09:00+01:00?tz=Europe/Berlin&remind)
[5 Dec 2026](hiki:date/2026-12-05)                                   ← a plain date, all day
[⏰ 5 Dec 2026](hiki:date/2026-12-05?tz=Europe/Berlin&remind)          ← all-day reminder: the recipient's default time
```

- The URL carries **wall time with its offset** (an exact instant the server can compute without a time zone database)
  **and the IANA zone** (display, DST-correct edits, recurring later). The label is what other renderers show; the
  editor re-renders it from the URL in the viewer's zone ("Fri 5 Dec, 09:00"; another zone adds "(15:00 your time)" in
  the tooltip). `MarkdownExport` writes the label without the emoji.
- **Identity = the RTC char id of the `[`**, exactly as page mentions (`mentionId`). Copy-paste creates new chars and so
  a new reminder; editing the date keeps the `[` and so the reminder; cut-and-paste is a delete plus an insert (the
  reminder is re-armed with the same time; a "done" state is lost — acceptable).
- Works in every block that has inline text (paragraphs, headings, list items, to-dos, table cells, callouts); not in
  code blocks and math.
- Offline-first for free: the chip is text; it syncs like text; the server schedules on commit (§2.3).

Alternative (B): a **block attribute** (a bell in the block's gutter, `reminder: <instant>` on the block). Pros: one
per block, survives retyping. Cons: a new block field in core/storage/sync, invisible in Markdown and exports, and
no way to put two dates in one line. Not recommended.

**State is server-side.** Pending / fired / snoozed-until / done live in the job row (§3), not in the text: marking a
reminder done must not need Edit on the page, and must not create a page edit for everyone. The recipient's app learns
the state through the Inbox sync (`me` channel); other viewers see only the date and the bell.

### 2.3 Scheduling on commit (server)

The same producer hook as page mentions (notifications-api.md §1): after a commit whose block text changed its set of
`hiki:date…&remind` links, the writer diffs old and new per block and calls `Reminders`:

- **added** → `schedule(jobId = "reminder:<ws>:<charId>", recipient = the operation's authorId, page, block, at)`;
- **changed date** → reschedule (pending only; a fired, not-done reminder whose date moves to the future is re-armed);
- **removed** (chip deleted, block deleted) → cancel the job and `retract` its Inbox item;
- epoch reset / retyped block → `rekey` (as `Notifier.rekey` for mentions).

Recipient: **the author of the operation that inserted the chip**, from the commit's principal (never from the text, so
nobody can set a reminder "for" someone by writing a URL). A chip written by a link holder (anonymous editor) or an
agent schedules nothing (Q7). An edit of the date by someone else re-times the creator's reminder (they can see who in
the page history; Q6 offers the alternative).

### 2.4 Who gets it

- **v1: the creator only.** That covers "remind me".
- **Later (Q5): remind someone else.** In the popover, a "Remind" field with "Me" as an input chip and `@` to add
  members who have View; stored as `&for=<userId>,<userId>` in the URL, checked against the author's rights at commit
  (only people the author could @mention). The recipient's item says "Jan set a reminder for you". Needs rate limits
  (§3.6) because it is a way to put things into someone's Inbox at a chosen time.

### 2.5 Delivery

At the time the runner (§3) calls `Notifier.notify(recipient, Reminder event)`:

- **Inbox item** (new `NotificationKind.Reminder`, sourceKey `reminder:<ws>:<charId>`, `fresh = true`, actor `null`,
  target `?block=…&reminder=…`, excerpt = the block's text with the chip as its label). Row: `alarm` in a
  `tertiaryContainer` disc, "**Reminder** · Fri 5 Dec, 09:00", the block text, trailing actions **Snooze ▾ · Done**;
  the row opens the page scrolled to the chip (highlight 2 s, as mentions). Included in the **Mentions** filter
  ("Mentions & reminders") or its own filter chip (Q3).
- **Snackbar** if the app is open and focused (ui-snackbar.md): "Reminder: Send the Q1 numbers to Mira" · **Open** ·
  ✕, 10 s, then it stays in the Inbox.
- **OS notification** while the app runs but is not focused: desktop via Compose `Tray`/`TrayState.sendNotification`
  (Linux: libnotify via AWT/DBus; macOS/Windows native); web via the Notification API (permission asked once, the first
  time someone **creates** a reminder, never on load); Android via `NotificationManager` while the app process lives.
  Actions where the platform has them: Snooze 1 h · Done; the click opens the page.
- **Closed app**: Web Push (Phase S4, hard part 3), Android background (S4), email (later, `SmtpNotifier`).
- The delivery filter still applies (§4 of notifications-api.md): **no View on the page at fire time → nothing is
  delivered**, the job ends `skipped`. Mutes do not apply to reminders (you asked for it).
- `withinRate`: reminders bypass the per-recipient rate (they are rate-limited at creation, §3.6).

### 2.6 Snooze, done, states

- **Snooze** (Inbox row, snackbar, OS notification): menu *In 1 hour · This evening (18:00) · Tomorrow (09:00) ·
  Next week · Pick…*. Server-side only: the job's `run_at` moves, the Inbox item is archived until it fires again
  (then `fresh` again). The text is not changed.
- **Done**: archives the item and marks the job `done`.
- **Chip states** (the recipient's view; others see "upcoming" styling with the date only):
  - *Upcoming*: `secondaryContainer` chip, `alarm` icon.
  - *Due today*: `primaryContainer`, label "Today, 09:00".
  - *Overdue* (fired, not done): `errorContainer`, label "Yesterday, 09:00" / "5 Dec, 09:00", icon `alarm`.
  - *Snoozed*: as upcoming, icon `snooze`, tooltip "Snoozed until 18:00".
  - *Done*: no fill, `onSurfaceVariant` text, icon `check`; tooltip "Done".
  - A plain date chip (no bell): `surfaceContainerHigh`, `calendar_today`.
- Clicking the chip (recipient): the popover with the date, plus **Mark as done / Snooze** when fired.

### 2.7 Page moved, trashed, deleted; access lost

| Event | Reminder |
|---|---|
| Page moved within the workspace | nothing (ids unchanged) |
| Page moved across workspaces (move saga, move-across-workspaces.md) | the saga re-creates blocks under new ids: the move calls `Reminders.rekey(oldWs, newWs, idMap)` like `Notifier.rekey`; until that is built, reminders on a moved page are cancelled and the creator gets one Inbox item "Reminders on Q1 plan were removed by a move" (Q9) |
| Page in the trash | job paused at fire time (`skipped_trash`, retried daily until restored or purged) |
| Page purged | cancelled (the existing `pagesPurged` hook) |
| Recipient loses View | not delivered at fire time; pending jobs stay (access may come back) and end at fire time |
| Recipient removed from the organization / account deleted | all their jobs cancelled (account deletion hook) |

### 2.8 Offline creation

The chip is text: offline edits sync later and the server schedules on commit. If the time is **already past when the
commit arrives**, the reminder fires at once, marked late ("Reminder · 2 hours late"). Fire time is always the server's
clock; the app shows "Will remind you when you're back online" on a chip created offline whose time passes before sync.

### 2.9 Recurring, agents, local mode

- **Recurring (later, Q8):** `&every=day|week|weekday|month` in the URL; the runner computes the next occurrence in the
  chip's zone (needs the time zone database on the server: hard part 2). Done on a recurring reminder ends that
  occurrence only.
- **MCP agents (Q7):** v1, a chip written by an agent is a date only (no reminder; like a mention of someone without
  access, it is dropped at commit). Later, a `set_reminder` tool that reminds **the agent itself** (its own inbox, §10),
  useful as a wake-up for follow-ups; never the owner.
- **Local mode** (desktop in-process server, no accounts, no inbox): v1 shows chips and dates, the bell is disabled
  with "Reminders need a Hiki server". Later: the desktop app fires reminders of local workspaces itself while running
  (it has the text and a clock), with catch-up at start.

### 2.10 Time zones

- Every user gets a **time zone preference** (`user_preferences.time_zone`, IANA name), set by the apps from the device
  zone on sign-in and changeable in Settings › Account ("Time zone: Automatic (Europe/Berlin)"). Used for all-day
  reminders, "Tomorrow 09:00" presets, digests and recurring reminders.
- The popover resolves presets in the device's zone and writes wall time + offset + zone.
- The server stores and compares **UTC instants** only (`run_at`); it needs the zone database only for recurring
  reminders and digests (hard part 2).

---

## 3. The scheduler backend

### 3.1 One table, in `accounts.db`

Hosted mode only (where the Inbox is). Next free `accounts.db` migration key (13 → 14 today; take the next free key at
build time — other worktrees hold placeholders).

```sql
CREATE TABLE scheduled_jobs(
  id TEXT PRIMARY KEY,            -- the idempotency key: 'reminder:<ws>:<charId>', 'check:links-unused', …
  kind TEXT NOT NULL,             -- 'reminder' | 'check' | later 'digest', 'push-retry', …
  owner_id TEXT,                  -- the recipient (user jobs); NULL for system jobs
  workspace_id TEXT, page_id TEXT, block_id TEXT,
  run_at INTEGER NOT NULL,        -- next due, epoch ms UTC
  state TEXT NOT NULL,            -- pending | running | done | cancelled | skipped | failed
  payload_json TEXT NOT NULL DEFAULT '{}',   -- per kind: the reminder's zone and label, a check's settings snapshot
  attempts INTEGER NOT NULL DEFAULT 0,
  lease_until INTEGER,            -- set while running; a crash leaves it to expire
  last_run_at INTEGER, last_error TEXT,
  created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
);
CREATE INDEX scheduled_jobs_due ON scheduled_jobs(state, run_at);
CREATE INDEX scheduled_jobs_owner ON scheduled_jobs(owner_id, state, run_at);
CREATE INDEX scheduled_jobs_page ON scheduled_jobs(workspace_id, page_id);
```

Why `accounts.db` and not the workspace files: workspace databases are opened on demand and closed by the sweeper;
the runner needs one index over everything due, and the Inbox it writes to is in `accounts.db` too. Why not a separate
`scheduler.db`: one more file to back up, restore (A33 whole-server restore swaps `accounts.db`) and migrate; the job
table is small (a row per pending reminder plus a dozen system rows).

### 3.2 The runner

One coroutine, `JobRunner.start(scope)`, the same shape as `LinkService.runExpiryScheduler()`:

```
loop:
  now = clock.now()
  claim ≤ 50 due rows:   UPDATE scheduled_jobs SET state='running', lease_until=now+5min, attempts=attempts+1
                         WHERE id IN (SELECT id FROM scheduled_jobs WHERE state='pending' AND run_at<=now
                                      ORDER BY run_at LIMIT 50) RETURNING …
  for each: handler(kind).run(job)  → Done | Reschedule(at) | Skip(reason) | Retry(error)
            write the outcome in its own transaction
  next = SELECT MIN(run_at) WHERE state='pending'
  wait min(next-now, 1h), or until wake() (every schedule/cancel/reschedule calls wake)
```

- **At-least-once, idempotent handlers.** A crash between "delivered" and "marked done" runs the job again; the
  reminder handler calls `Notifier.notify` with the same sourceKey (an upsert), so the second run changes nothing
  visible. A check run recomputes its result set and upserts items keyed by `check:<name>:<subject>`.
- **Startup:** rows left `running` with `lease_until < now` go back to `pending` (crash recovery). Single process, so
  the lease is only for crashes; it also makes a later multi-process runner possible.
- **Retry:** exponential backoff 1 min · 2 · 4 … capped at 1 h; after 8 attempts `failed` with `last_error` (shown on
  the admin account's Scheduled jobs page).
- **Catch-up without a burst:** after downtime, due rows are handled oldest first in batches of 50 with a short pause
  between batches. Reminders more than 15 minutes late are delivered with "late" (the Inbox row says "2 hours late");
  **OS notifications are collapsed** to the newest three plus "and 12 more reminders" so a server back from a weekend
  doesn't fire 40 toasts. Periodic system jobs **coalesce**: they run once and compute the next run from *now*, never
  once per missed interval.
- **Native and JVM:** pure common code (coroutines, the existing SQLite layer, `Clock`), no threads or timers of its
  own; nothing platform-specific.

### 3.3 User jobs and system jobs share it

| | User jobs (reminders) | System jobs (checks) |
|---|---|---|
| Created by | the writer on commit (§2.3), Snooze | seeded at startup (`INSERT OR IGNORE` one row per check) |
| `id` | `reminder:<ws>:<charId>` | `check:<name>` |
| After running | `done` (or `pending` at the snooze/recurrence time) | `pending` again at the next run (daily 04:00 server time, after the 03:00 backup) |
| Owner | the recipient | none; results go to creators and admins (§4) |

**The existing loops stay loops** (Recommendation ★, Q11): hourly compaction, `Accounts.maintenance()`, the link
expiry loop and the backup schedule are cheap, idempotent and recompute from the database; moving them buys nothing
now. The job table is for work that has a **time of its own** (a reminder) or **results someone acts on** (a check).

### 3.4 Clock and time zones

- `JobRunner(clock: Clock, …)`; `run_at` and all comparisons in UTC epoch ms.
- Daily system runs at "04:00 server time" use the server's zone, as backups already do (`CivilTime.local`).
- User-facing times are computed by the apps (popover) or from the user's `time_zone` preference (digests).

### 3.5 Tests with a fake clock

`TestClock` (already the pattern: `Backups.tick()`, `LinkService.wake()`), plus `JobRunner.runDue()` for one pass:

- schedule at T, advance to T−1 s → nothing; T → one Inbox item; run again → still one (idempotent);
- crash simulation: claim, drop the runner, restart with time past the lease → delivered once;
- downtime: 120 reminders due over 3 days, restart → all delivered in order, ≤ 50 per pass, one "and N more" OS batch;
- snooze → archived, fires again at the new time with `fresh`;
- chip deleted before T → job cancelled, item retracted; page trashed → skipped; View lost → not delivered;
- DST: a reminder at 02:30 local on the spring-forward day (wall time doesn't exist) → 03:30, written by the app
  (the offset in the URL makes the server side trivial);
- checks: a link last used 91 days ago → one item to its creator; Keep → no item for 90 more days.

Targeted unit tests in `server/commonTest` and the simulation budget as usual (memory "Test budget").

### 3.6 Limits

- **Per user: 500 pending reminders**, 100 created per hour (the commit refuses the extra chips' scheduling and the
  editor shows the chip with a "Too many reminders" state; the text still saves).
- Times **≥ now − 7 days** (older: a plain date, no reminder) and **≤ now + 5 years**; minute resolution.
- Per page: 200 pending reminders (protects the page-mention-style diff on large pages).
- Remind-others (later): ≤ 20 per author per day, only people the author may @mention.

---

## 4. Scheduled checks (system)

### 4.1 Usage logging for links (privacy-preserving)

Today: `links.last_used_at`, minute resolution. To judge "low recent usage" add **weekly counts**, nothing else:

```sql
CREATE TABLE link_usage(link_id TEXT NOT NULL, week TEXT NOT NULL,   -- ISO week '2026-W49'
                        opens INTEGER NOT NULL, PRIMARY KEY(link_id, week));
```

- **One "open" = a new anonymous link session** (or a signed-in person's first resolve of the link that day), counted
  in the same place `recordUse()` is called. Not requests, not page views.
- **No IP, no user agent, no viewer identity, no pages viewed.** Kept **13 weeks**, deleted with the link
  (`purgeRevoked`) and pruned in `Accounts.maintenance()`.
- `last_used_at` stays as is; the link rows in Share and in the admin pages add "12 opens in the last 4 weeks".
- Audit: unchanged (link create/revoke/settings are already audited; opens are not).

### 4.2 The checks

Each is one system job (`check:<name>`), daily. Each result is a **finding** about a subject (a link, a guest, …),
kept in a small table so the admin page can list them and "Keep" can silence them:

```sql
CREATE TABLE check_findings(check_name TEXT NOT NULL, subject_id TEXT NOT NULL, org_id TEXT, workspace_id TEXT,
  found_at INTEGER NOT NULL, detail_json TEXT NOT NULL, state TEXT NOT NULL,   -- open | kept | resolved
  kept_until INTEGER, kept_by TEXT, PRIMARY KEY(check_name, subject_id));
```

| # | Check | Finds (defaults) | Tells | Actions |
|---|---|---|---|---|
| C1 ★ | **Unused public links** | active links with audience **Anyone** (and, setting, Signed-in) not opened for **90 days** (never opened: created ≥ 90 days ago) | the creator (Inbox) + the Checks page | **Revoke** · **Keep** (silences 90 days) |
| C2 ★ | **Public links without expiry** | Anyone links with no `expires_at`, older than **6 months** | creator + Checks page | **Set expiry** (30 days, editable) · **Keep** |
| C3 | **Links expiring soon** | active links expiring within **7 days** that were opened in the last 4 weeks | the creator | **Extend 30 days** · **Let it expire** |
| C4 ★ | **Guests about to be removed** | guest accounts whose remove-after date is within **7 days** (guest-accounts.md ★Q6) | whoever invited them + Owners/Admins | **Extend** · **Remove now** · **Let it happen** |
| C5 | **Agent keys** | keys expiring within 14 days, or agents unused 30 days (the Agents page's filters, made a notification) | the agent's owner | **Renew key** · **Revoke** |
| C6 | **Stale unresolved comments** (optional, **off** by default) | open threads with no activity for **30 days** | a **weekly digest** to the thread's starter only: "3 open threads on 2 pages have been quiet for a month" | **Resolve** · open the thread |
| C7 | **Unused files** (`files-unused`, [files.md](files.md) §5) | files and pictures on no page and in no saved version for **7 days** (fixed; no organization setting, not on the Checks page) | the person who uploaded it, if they still see it (nobody for agents and link holders) | **Delete** · **Keep** (90 days, for everyone) · **Show in Files** |
| S1 ★ | **Backups** (server) | no successful backup in **2 days**, or the last one failed | the admin account: Overview badge + Checks results | Open Backups |
| S2 | **Storage** (server) | data volume > **90 %** full, or an organization at ≥ 90 % of its quota | admin account (Overview badge) / Owners (Checks) | Open Storage |
| S3 | **Scheduler health** (server) | jobs `failed`, or the runner more than 1 h behind | admin account | Open Scheduled jobs |

Personal-workspace links (owned by a user, not an organization) are checked with the defaults and told to their
creator only; the Checks page lists them without titles, as Share links already does.

### 4.3 Where results show

- **The creator's Inbox:** new kinds `LinkCheck`, `GuestCheck`, `AgentKeyCheck`, `CommentDigest` (actor null, an icon
  disc). Example (mockup "Link check"): "Your public link to **Q1 launch plan** hasn't been opened in 90 days" · "Anyone
  with the link · created 14 Mar · last opened 2 Sep" · **Revoke** (text button, error colour) · **Keep** (text button).
  One item per link, upserted daily (sourceKey `check:links-unused:<linkId>`), so it never piles up; Keep or Revoke
  archives it. The item retracts itself when the link is used again or revoked elsewhere.
- **Organization Owners and Admins: a new page Organization › Checks** (`OrgArea.Checks`, icon `fact_check`, rail
  badge with the open count). Mockup "Admin":
  - Head: "Checks", sub "Daily at 04:00 · last run today 04:00 · Run now".
  - **Findings** grouped by check, connected lists; each row: subject (link: page title or "A personal page",
    audience tag, creator), detail ("Last opened 2 Sep · 0 opens in 13 weeks"), trailing **Revoke** / **Keep** (two
    actions → `acts2` wrap on narrow). Chips: All · Links · Guests · Agents · Kept.
  - **Settings** section (or Settings › Sharing, Q10): one row per check with an M3 switch and its threshold as a
    select ("90 days ▾"), and "Tell: Creator / Creator and Admins" as a connected button group.
  - Empty state: `verified` "Nothing needs a look".
- **The admin account** (no content, no inbox): server checks (S1–S3) as **Overview** tiles/badges, and a new
  **Server › Scheduled jobs** page: the system jobs (name, last run, next run, state, last error) and counts of pending
  user jobs (no titles, no owners: the admin account never reads content). "Run now" per system job.

### 4.4 Who configures

- Org checks (C1–C6): **Owners and Admins**, per organization, stored with the organization's settings
  (`org settings_json`, already holding allowGuests/allowPublicLinks). Defaults as in §4.2.
- Server checks (S1–S3) and the daily run time: the admin account (Server › Scheduled jobs).
- Each person can mute check notifications for themselves (Settings › Notifications: "Tell me about my unused links").

---

## 5. Hard parts

1. **Identity of a reminder in collaborative text.** Using the `[`'s RTC char id (as page mentions do) makes copy,
   paste, undo and epoch resets behave, but the diff must run on every committed text change of a block with a reminder
   link — the same cost as mentions today; large pages with many chips need the per-page cap.
2. **Time zones on the server.** Recurring reminders and "09:00 in the user's zone" digests need the IANA database.
   kotlinx-datetime reads `/usr/share/zoneinfo` on Linux native; the container image must ship `tzdata` (or the server
   bundles a zone file). v1 avoids it by putting the offset into the chip's URL and computing presets in the app.
3. **Web Push.** Needs VAPID (ES256 signatures) and aes128gcm payload encryption with P-256 ECDH. The JVM has it (Bouncy
   Castle); **the native server has only libsodium, which has no P-256** — options: link OpenSSL's libcrypto via cinterop,
   a small pure-Kotlin P-256, or send **payload-less pushes** (still need VAPID signatures) that make the service worker
   fetch `/api/me/inbox`. Plus subscription storage, expiry, and the browser permission UX.
4. **Android in the background** without Google services (no FCM): WorkManager polling (≥ 15 min, battery-optimized,
   unreliable) or UnifiedPush. Desktop is easy only while the app runs.
5. **Catch-up and duplicates.** At-least-once is simple; the visible guarantee "no duplicate toasts, no burst after
   downtime" lives in the client (collapse OS notifications by Inbox version) and in the late flag.
6. **Move across workspaces** re-creates blocks; reminders need a rekey step in the saga or they are lost.
7. **Usage logging without tracking**: counting "opens" per week must not become a per-visitor log; review with the
   security checklist (deploy.md) before shipping.

---

## 6. Phases and effort

| Phase | Content | Effort |
|---|---|---|
| **S0** Scheduler core | `scheduled_jobs` migration, `JobRunner` (claim, lease, retry, catch-up, wake), handler registry, fake-clock tests, admin account's **Scheduled jobs** page (read-only + Run now) | 2–3 days |
| **S1** Reminders v1 | core: `hiki:date` link parse/render/export, `NotificationKind.Reminder`; server: commit diff → schedule/cancel/rekey, delivery, snooze/done API, limits, `time_zone` preference; app: slash entries, Remind me popover + date/time picker, chip states, Inbox row with Snooze/Done, snackbar, desktop tray + web Notification API while open. UI and backend in parallel behind a stub seam | 6–8 days |
| **S2** Link checks | `link_usage` logging, `check_findings`, checks C1–C3, creator Inbox items with Revoke/Keep/Set expiry, Organization › Checks page with settings, rail badge | 4–5 days |
| **S3** More checks | C4 guests, C5 agent keys, S1–S3 server health on Overview, per-user mute | 2–3 days |
| **S4** Out-of-app delivery | Web Push (VAPID; native crypto decision), Android background, OS-notification actions | 4–6 days |
| **S5** Later | recurring reminders (tzdata in the image), remind others, C6 comment digest, agent `set_reminder`, local-mode reminders, email (`SmtpNotifier`) | 1–2 days each |

S0 + S1 is the useful slice for `/remind`; S2 answers the "old public links" part.

---

## 7. Open questions (with recommendations)

1. **One chip for dates and reminders?** ★ Yes: `/date` and `/remind` insert the same `hiki:date` chip; the bell is a
   switch in its popover. Alternative: a reminder-only chip (`hiki:remind/…`), simpler but no plain dates later.
2. **Inline chip or block attribute?** ★ Inline chip (§2.2 A): offline, Markdown-visible, several per line.
3. **Where is the list of my reminders?** ★ (A) An Inbox filter chip **Reminders** with two sections, *Upcoming* (pending,
   snoozed: from the job table) and *Fired* (the Inbox items) — one place for "things that want my attention".
   (B) Its own sidebar destination "Reminders" under Inbox: more visible, one more row in a sidebar the user keeps lean.
4. **Do other viewers see the bell?** ★ Yes, the date and a bell (so nobody deletes a chip thinking it's just a date),
   but not the state (upcoming/overdue/done is the recipient's). Alternative: others see a plain date chip.
5. **Remind someone else?** ★ Later (S5), only members the author could @mention, rate-limited; v1 is "me" only.
6. **Someone else edits my reminder's date:** ★ my reminder follows the text (it's the page's truth; the history shows
   who). Alternative: freeze the creator's time and show a conflict dot. Not worth it.
7. **Agents:** ★ v1 agent-written chips are dates only; later `set_reminder` for the agent's own inbox. Never to the owner.
8. **Recurring reminders:** ★ later (S5), after tzdata ships in the image; `&every=` in the URL.
9. **Reminders on a page moved to another workspace:** ★ rekey in the move saga (S1 if cheap, else an Inbox note that
   they were removed).
10. **Check settings: on the Checks page or in Settings › Sharing?** ★ On the Checks page (settings next to their results;
    Settings keeps policy switches). Alternative: in Settings, with Checks only listing findings.
11. **Move existing loops (maintenance, expiry, backups) into the job table?** ★ No, not now (§3.3); revisit if one of
    them needs results or a per-item time.
12. **"Keep" on an unused link:** ★ silences that link for one more threshold period (90 days), then it can come back;
    "Don't ask again for this link" in the ⋯ menu. Alternative: Keep forever.
13. **Who hears about unused links?** ★ The creator in the Inbox, and the Checks page for Owners/Admins (no Inbox item
    for admins unless the creator is gone or the setting "Creator and Admins" is on).
14. **Stale comments:** ★ off by default (the user doubts it's needed); if on, a weekly digest to the thread's starter.
15. **Default reminder time for all-day reminders:** ★ 09:00 in the recipient's zone, changeable in Settings ›
    Notifications.
16. **Local mode:** ★ v1 dates only; app-side reminders later.
17. **Usage logging granularity:** ★ opens per ISO week, 13 weeks, no identity. Alternative: only `last_used_at` (no
    counts) — enough for C1 alone, but "low usage" (1 open in 3 months) needs counts.

---

## 8. Built (2026-12-04)

### Versions

- **`accounts.db` 14 → 15** (`AccountsSchema.schedulerStatements`): `scheduled_jobs` (+ `subject_state`), `link_usage`,
  `check_findings` (+ `never_ask`). Fixture `server25-accounts15`. **No OPS or workspace schema bump** (OPS 25, workspace
  schema 25 unchanged): chips are ordinary inline text.
- Allowlisted account preference `time.zone` (no schema change); `OrgSettingsBody.checks` (JSON, defaults).

### How a chip says whose reminder it is (Q4)

`[5 Dec 2026, 09:00](hiki:date/2026-12-05T09:00+01:00?tz=Europe/Berlin&remind=<tag>)`; all day:
`hiki:date/2026-12-05?tz=…&offset=+01:00&remind=<tag>` (09:00 at that offset). **`<tag>` is an opaque, random per-user
reminder tag** (16 characters, `user_preferences` key `reminders.tag`, created on first use, never served by
`GET …/preferences`, not writable by clients, handed to the apps by `GET /api/v1/me/reminders`).

Why not the user id: user ids already appear in text through @mentions, so `remind=<userId>` would let every reader
(including agents via `read_page`, and anyone with the raw Markdown) see *who* has a reminder on a line — exactly what
Q4 hides. A server-mapped opaque id per reminder would need a server round trip before a client can tell whether a chip
is its user's (bad offline). The per-user tag gives both: the owner's app recognises its chips offline; others learn
only that two chips belong to the same unknown person. The label carries no emoji, so exports and other renderers show a
plain date too.

Server rule: a newly added chip is scheduled **only when its tag is its writer's own** (the commit's principal); a copy
of someone's chip in another person's edit schedules nothing. Later edits by anyone re-time it (Q6, the owner stays the
job's owner); removing the chip or its tag cancels it. A chip with someone else's tag opens as a plain date with Change
and Remove but **no Remind me switch** (turning it on would take the reminder from its owner).

### Decisions the doc didn't cover

- Reminder state lives in `scheduled_jobs.subject_state` (`upcoming | snoozed | fired | done`) beside the runner's
  `state`; payload `{url, dueAt, excerpt, firedAt}`. Cancelled reminders' rows are deleted (nothing left to show).
- A job re-armed while it runs (new time from the text) ends `pending` at the new time, not `done`.
- Periodic system jobs: `Done`/`Skip` → next run from *now*; `Retry` backs off 1·2·4… min ≤ 1 h, `failed` after 8.
- The app keys a chip's server state by (block id, chip URL) from `GET /api/v1/me/reminders`; the server keys by the
  `[` char id. A chip the server doesn't know yet shows its state from its time ("will remind you when you're back online").
- `/remind` lists Date too (as the mockup); `/date` opens the same popover titled "Date" with the switch off.
- OS notifications: desktop via AWT `SystemTray` (an icon is added on the first reminder only), web via the
  Notification API (permission asked when someone sets a reminder), **Android: none in v1** (no app context in common
  code; S4). Arrivals after downtime collapse into one snackbar / notification ("3 reminders arrived late").
- Move across workspaces: after the import, each moved reminder is matched to the target block's chip by URL (the
  import seeds new text states, so char ids change) and its job and Inbox item are rekeyed with their state; a job the
  import's own commit armed under the new id gives way. A chip not found is cancelled.
- Check items: kinds `LinkCheck`, `GuestCheck`, `AgentKeyCheck`, `CommentDigest` (+ `NotificationEvent.check`);
  mutes don't apply to reminders or checks. Keep retracts the item for everyone; "Don't ask again" (Q12) sets
  `never_ask`. A finding's recipients: the creator; plus Owners and Admins with "Creator and Admins" or when the creator
  is gone. `POST /api/v1/me/checks/action` lets the creator or the organization's Owners/Admins act.
- Organization settings changes from clients keep `checks` (an older app sending defaults can't reset them); only the
  Checks page changes them.
- Guest (C4) and agent-key (C5) findings belong to the server organization. C5 offers Revoke / Keep (no "Renew key": a
  new key needs its owner). C4 offers Extend 30 days / Let it happen ("Remove now" stays on People).
- Server health (S1 backups, S2 storage, S3 scheduler) shows live on Server › Scheduled jobs ("Server health") and as
  Overview warnings (the backup and disk warnings existed; failed or > 1 h late jobs are new). No separate jobs for them.
- C6 runs weekly (`Cadence.Every(7 days)`), reads only thread/comment times and authors, never text.

### Not built (later phases or skipped)

S4/S5 as planned; the per-page cap of 200 and per-user 500 pending are enforced, the "100 created per hour" rate and the
editor's "Too many reminders" chip state are not; Settings › Notifications mute and the default reminder time setting
are not built (09:00 fixed); the apps don't write `time.zone` yet (the server doesn't need it in v1); admin pages have
no screenshots (server-rendered HTML; covered by route tests).

## 9. Review round 1 (2026-12-04)

- **Keys leaking into the editor (bug).** Cause: an editor popover is a focusable `Popup` (its own focus owner), but
  the block being edited keeps the main window's focus the whole time. Whenever the popover held no focused node —
  after *Pick a date and time…* swapped the field out, after *All day* disabled the hour field, after a click on a row —
  window key events reached that block field; Backspace in the (empty) block deleted the block. Fix, general for every
  focusable popover over a page editor (`io.hiki.app.ui.PopoverKeyGuard`): such popovers (`EditorPopover`: link,
  formula, chip popovers; `HikiMenu`, `HikiPanelMenu`, the embed `PagePickerMenu`, the property date picker, Remind me)
  **claim** the editor's keys while shown — the editor's root key handler drops every key event while claimed — and
  `EditorPopover` / Remind me **keep the focus inside** (a holder takes it whenever nothing inside has it; Esc there
  dismisses).
- **Remind me is a segmented menu** (`HikiMenuContent`, standard colours, 320 dp): the title and the free-text field in
  the top segment (autofocused, `event` icon), the parsed time (when the text parses) and the presets and *Pick a date
  and time…* below, then *Remind me* (switch) with the zone footer. In the field ↑/↓ move the highlight through all
  rows (switch included) and Enter picks; in the picker and on a clicked chip ↑/↓ move the focus. The picker: the month
  grid segment, the time segment (hour : minute, *All day*), *Set reminder* / *Back* as rows. A clicked chip: its date
  (*Change*), *Snooze* (opens a "Snooze until" segment), *Mark as done* / *Mark as not done*, *Remove reminder* (danger).
  Phone: the same menu in the modal bottom sheet.
- **Parser**: "in" is optional and amounts may be words: "two days", "2 days", "2days", "3h", "an hour", "a week",
  "1 week later", "2 days from now", "next friday 9", "next monday 2pm" (dates like "24 dec" and times like "9 am" keep
  their meaning).
- **Done / not done.** `GET /me/reminders` now lists done reminders too; `POST /me/reminders/undone` makes a done one
  upcoming again (its time ahead: pending at that time) or fired (its time past: no new firing, its Inbox item back in
  the inbox). The app's `RemindersController` is the one state for the chip, its menu, the Inbox row and the Reminders
  list: Done / Not done change it at once (optimistic), the server's answer replaces it, a refused change falls back to
  the server's state, and the Inbox refetches (the server archived or restored its item). Before, Done removed the item
  locally, so the chip fell back to its time and showed a past reminder as **overdue (red)** — that was the bug.
- **Chip states**: done = no fill, 38 % outline, `check`, `onSurfaceVariant`, the label struck through; overdue
  (`errorContainer`) only while fired and not done.
- **Inbox rows**: a reminder row has 16 dp at the end (M3 list item) instead of 8; its actions show on archived rows too
  (a done reminder: *Mark as not done*).
- **A place for all reminders: the Inbox's Reminders filter** — Upcoming (pending and snoozed), Fired (the Inbox items),
  Done. Chosen over a new sidebar entry: the filter already existed and listed Upcoming above Fired, so the place is one
  section away and needs no new navigation; the plain Inbox keeps showing only fired reminders. Each row opens the page
  at the chip; Snooze ▾ · Done, or *Mark as not done*.
- **Date properties.** The date picker of a page's date property has a *Remind me* checkbox row (with a Hiki server):
  09:00 that day in the user's zone, or the value's time for a date and time. **Nothing is written into the value**:
  the value stays a plain date for everyone, which is the §8 decision taken to its end — the reminder is the user's
  own row (`reminder:<ws>:value/<pageId>:<path>/<userId>`, payload `valueId`), set with `POST /me/reminders/value`
  (View needed). A tag inside the value would have changed `PropertyValue.Date` (the server decodes operations
  strictly), i.e. an OPS bump, for no gain: the server already knows whose reminder it is. The commit hook plans a
  `ValueReminders` item when a date value changes; every person's reminder on it follows the new date at the offset and
  zone it was set with, and ends when the value is cleared or isn't a date (done stays done, as chips). The value shows
  a small `alarm` after it for its owner. Not done: the database grid's date cells (the row's page has the checkbox);
  a value reminder on a page moved across workspaces is cancelled.
- **No version bumps**: OPS 25, workspace schema 25, `accounts.db` 15 unchanged (new routes and optional wire fields
  only; `ReminderItem.valueId` is optional).
