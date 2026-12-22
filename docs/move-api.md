# Move and copy to another workspace: the API

> Status: **built** (2026-11-24): server routes, and the app's client `HttpMoveBackend` (`app/src/moveClient`) wired
> for hosted workspaces; see move-across-workspaces.md "Status" for what is still open. Design and decisions:
> [move-across-workspaces.md](move-across-workspaces.md) §10 "Decided". Wire types:
> `core/src/commonMain/kotlin/io/hiki/core/accounts/MoveWire.kt` (KDoc is the reference). App seam: the UI branch's
> `app/src/commonMain/kotlin/io/hiki/app/move/MoveBackend.kt` (UI-shaped types; its HTTP implementation maps these wire
> types onto it, see "Mapping to the UI seam" below).

Field names below are the JSON names.

## Routes

| # | Route | Body → answer | Dialog step |
|---|---|---|---|
| 1 | `GET /api/v1/move-targets?from=<src>&roots=<id,id>` | → `MoveTargetsResponse` | the workspace dropdown |
| 2 | `GET /api/v1/w/{target}/moves/destinations` | → `MoveDestinationsResponse` | the list in another workspace |
| 3 | `POST /api/v1/w/{src}/moves/preview` | `MovePreviewRequest` → `MovePreview` | conflict pop-ups, then the review |
| 4 | `POST /api/v1/w/{src}/moves` | `MoveCommitRequest` → `MoveResult` | Move / Copy button; snackbar + type toast |
| 5 | `POST /api/v1/moves/{moveId}/undo` | → `MoveUndoResult` | snackbar Undo (10 min, mover only; a copy goes to the trash) |
| 7 | `GET`/`PUT /api/v1/w/{id}/settings/agents` | `AgentsAllowedSetting` | the "Agents allowed" switch |
| 6 | `GET /api/v1/pages/{pageId}/location` | → `PageLocation` | link forwarding: "Open in Ontic Labs" |

All need a signed-in user (sessions and app passwords; agents and link sessions get 404). Hidden and missing read
the same (404). Online only.

## Move or copy (decision 3)

`move-targets` decides per source and picks:

| Source | Caller | `moveUnavailable` | `copyUnavailable` | Dialog |
|---|---|---|---|---|
| own personal workspace | owner | null | null | "Move to…" |
| shared workspace | workspace Admin (incl. org Owner/Admin) with Full on the subtree | null | null | "Move to…" (copy available too) |
| shared workspace | member/guest with Full on the subtree | `adminsOnlyMoveOut` | null | "Copy to…" |
| any | not Full on a root or a page below it (visible or not) | `needsFullAccess` | `needsFullAccess` | only "This workspace" |

Copy = new ids for every page and block, the original stays, same access/agent/type checks, no undo (`undoUntil`
null). `mode` is `move` or `copy` in preview, commit and result.

Targets (decision 10): the caller's **own** personal workspace and shared workspaces where they can add pages (top
level, or under a page they can edit). Never someone else's personal workspace, never the source.

## Conflicts → pop-ups

`MovePreview.conflicts[]`, each `{kind, subject, reason?, pageCount, resolutions[], memberCount?}`:

| `kind` | Pop-up | `resolutions` (first = default) |
|---|---|---|
| `agent` (`reason`: `agentsOff`, `ownerMayNotAdd`, `agentsRowNone`, `aboveOwner`, `ownerNoAccess`) | "Agents aren't allowed in X" when `agentsAllowedInTarget == false`, else "Agents can't come along" | `remove` |
| `agentsRow` | same pop-up | `remove` |
| `cannotShare`, `guestsOff`, `link`, `membersCap` | "You can't share pages in X" | `remove` |
| `workspaceGroup` | review row "Share with each person / Remove" | `shareWithEach`, `remove` |

Commit must send one `MoveChoice{subject, resolution}` per conflict, else 409 `conflictsUnresolved`. Cancel = don't
commit. Nothing is removed until commit.

## Review

`keeps[]` (subject, name, detail, level), `gains[]` (`targetMembers` with level, `targetAdmins`), `loses[]`
(`sourceMembers`, `typeGrantHolders`, `workspaceAgents` with counts), `types[]` (`TypePlan`: default `choice`,
`options[]` with `unavailable` reason, `unmatchedProperties`, `lossy`), `savedViewsBecomeLocal`, `notes[]`
(`databaseQueriesReresolve`, `linksForward`, `undoNotCtrlZ`, `groupExpanded`, `copyNewIds`), `pageCount`,
`rootTitles`, `targetName`, `destinationTitle`.

Type defaults (decision 6): `useTheirs` when the target has a type of the same name whose properties match by name and
kind; else `bringCopy` when the caller may edit types there (`unavailable: needsSchemaEdit` otherwise); else
`keepAsProperties`. The caller may override with `types[]` in the commit.

### Saved views (§3.2, built 2026-11-25)

- `savedViews[]` (`SavedViewPlan {savedViewId, name, kind (table|board), tabPages, tabPageTitle?, otherPages, typeId?,
  typeName?}`): first the saved views the moved database blocks show as tabs (live slots, in page order), then the
  self-contained saved views (`savedViewsOfType` + `isSelfContained` over the type closure) of each type of `types[]`.
  Only views the caller can see in the source (`canViewSavedView`); hidden, deleted or unreadable ones never appear.
  `otherPages`: pages staying in the source that show it, among those the caller can see. `typeId` on a tab view: the
  single type its query reads (null when several). Empty: the section isn't shown.
- `mayCopySavedViews`: `EditSavedViews` in the target (Admin or Editor). `savedViewsBecomeLocal`: the number of tab views
  (they become local when not copied).
- Commit `bringSavedViews` (default true; false without `mayCopySavedViews`). On: each tab view and each type view whose
  type's choice isn't `keepAsProperties` is created in the target **with its own id** (the source keeps its row; an id
  the target already has live is reused, not duplicated; one it has deleted or hidden makes the tab local). Off: each
  tab slot becomes a `Local` slot with the view's config at the same position (deleted slots too); type views stay.
  Slots of views hidden from the caller are left as they are (removed only if the target wouldn't let the caller name
  that id).
- Every copied or local view, and the moved blocks' own local views, is carried into the target's ids: `bringCopy` keeps
  ids, `useTheirs` maps properties by the resolution and else by name and kind, choices (a board's column order) by
  label; `keepAsProperties` and types the target lacks drop their fields (columns, footer cells and splits, group header
  fields, board columns). A brought copy renamed "Book 2" is renamed in queries and Custom… footers too.
- Undo of a move restores the moved blocks' original text (tabs pointing at the source's views) when the block still
  reads what the move wrote (`MoveRecord.blockTexts`). Copies stay in the target (a later move reuses them).

## Result → snackbar and toast

`MoveResult {moveId, mode, targetWorkspaceId, rootIds, pageCount, types[], removed{kind→count}, renumberedPages,
undoUntil, savedViewsCopied, savedViewsMadeLocal}` (`savedViewsCopied`: views created in the target, reused ones not
counted; `savedViewsMadeLocal`: tab views that became local views of their tables). `types[]` is `TypeOutcome {typeId, name, outcome, targetTypeId?, targetTypeName?, releasedProperties[]}`:
the toast reads e.g. "Book: uses Ontic Labs' Book · Rating kept as a page property".

## Errors (`ShareCall.Refused(error, reason)`)

| HTTP | `error` | `reason` | UI |
|---|---|---|---|
| 403 | `readOnly` | `needsFullAccess`, `adminsOnlyMoveOut`, `cannotAddHere`, `notMovable` | words the reason |
| 409 | `moveChanged` | — | preview again, "Something changed: check again" |
| 409 | `conflictsUnresolved` | — | (a bug: resend with all choices) |
| 409 | `undoExpired` | — | "Can't undo any more" |
| 413 | `quotaExceeded` | — | "Not enough storage in X" |
| 413 | `moveTooLarge` | — | "Move fewer pages at once" |
| 503 | `busy` | — | retry after a moment |
| 404 | — | — | `NotFound`: page/workspace gone or hidden |
| 429 | — | — | `RateLimited` |

## Sync-side signals

- Push rejection `moving` (retryable, the page is frozen during a move) and `moved` (with `targetWorkspaceId` only
  when the principal can view the page there; otherwise plain `notFound`).
- The source's feed removal of a moved page carries `targetWorkspaceId` (`{"remove":{"scope":…,"targetWorkspaceId":…}}`)
  and the socket's notice stays `status: "lost"` with `targetWorkspaceId`, both only for signed-in users who can view the
  page there (others get the plain removal and `lost`). An optional field rather than a new line kind: today's
  clients reject unknown feed lines. The app doesn't use it yet (U4).
- Rate limits per user: `POST …/moves` 10 a minute, `POST …/moves/preview` 60 a minute; 429 `rateLimited` +
  `Retry-After` (the client says "Too many moves at once").

## Settings

`agentsAllowed` (decision 4, default on): `GET /api/v1/w/{id}/settings/agents` (members) and `PUT` with
`AgentsAllowedSetting {allowed}` (Admins; 403 `readOnly` + `needsWorkspaceAdmin`).

## Mapping to the UI seam (feature/move-ui `MoveBackend`)

| UI | Wire |
|---|---|
| `moveTargets` → `MoveTargets(source, others, verbOut, unavailableReason)` | `MoveTargetsResponse`: `source`, `targets`; `verbOut` = Move if `moveUnavailable == null`, else Copy if `copyUnavailable == null`, else no others and `unavailableReason` from `moveUnavailable` |
| `MoveWorkspace.role` (`owner`/`admin`/`editor`) | `MoveTarget.role` (`owner` for the caller's personal workspace) |
| `destinations` → `DestinationTree` | `MoveDestinationsResponse` (`icon` → `iconKey`; recents are device-local) |
| `preview` → `agentConflict` | conflicts of kind `agent`/`agentsRow`; `workspaceDisallows` = `!agentsAllowedInTarget` |
| `preview` → `shareConflict` | conflicts of kind `cannotShare`/`guestsOff`/`link`/`membersCap` |
| `preview` → `workspaceGroups` | conflicts of kind `workspaceGroup` with `shareWithEach` among `resolutions`, `memberCount` |
| `preview` → `keeps`, `agents`, `gains`, `types`, `notes` | same names; the client words them |
| `commit(choices)` | `MoveCommitRequest`: `removeAgents`, `removeShares`, `choices` (`workspaceGroup` → `shareWithEach`/`remove` per group id), `types` |
| `MoveResult.typeOutcomes`, `targetWorkspaceName`, `undoUntilEpochMillis` | `MoveResult.types`, `targetWorkspaceName`, `undoUntil` (set for copies too: Undo trashes the copy) |
| `MoveCall.Changed` / `QuotaExceeded` / `Refused` | 409 `moveChanged` / 413 `quotaExceeded` (reason: bytes needed) / anything else |
| `locate` | `GET /pages/{id}/location`; 404 → null |
| `agentsAllowed(workspaceId)` / `setAgentsAllowed(workspaceId, allowed)` | `GET`/`PUT /w/{id}/settings/agents` |
| subject ids in `MoveSubject.id` / `MoveChoices.groups` | `"<kind>:<id>"` of the wire's `SubjectRef`, parsed back for `MoveChoice` |
