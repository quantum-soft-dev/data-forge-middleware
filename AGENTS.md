# data-forge-middleware Development Guidelines

## Tech Stack

### Backend
- **Java 25** (LTS) + **Spring Boot 4.1.1** (Spring Framework 7) + **Spring Security 7** (Auth0 OAuth2)
- **Spring Data JPA** + **PostgreSQL 16** (partitioned tables) + **Flyway 12**
- **AWS SDK v2** (S3) + **HikariCP** + **Micrometer** + **SpringDoc OpenAPI 3**
- **Auth0 2.26.0** (Management API) + **Hypersistence Utils** (JSONB)
- **Caffeine** (in-process, rate limiter buckets) + **Bucket4j** (rate limiting) + **Spring Framework retry** (`@Retryable`, `@EnableResilientMethods`)
- **Apache POI / commons-csv / commons-compress** + **java-diff-utils** (file diff) + **json-schema-validator**
- **JUnit 6 + Mockito + Testcontainers** (PostgreSQL + LocalStack S3)

### Frontend
- **React 19.2** + **TypeScript 5.6** + **Vite 5.4**
- **TanStack Query v5** + **TanStack Router v1** (code-based routes in `src/app/router.tsx`) + **shadcn/ui** + **Tailwind CSS 3.4**
- **@auth0/auth0-react 2.8.0** + **Axios** + **Zod** + **React Hook Form**
- **Vitest + React Testing Library**

## Project Structure

```
src/main/java/com/bitbi/dfm/
├── account/              # Account aggregate (multi-tenant root)
├── site/                 # Site aggregate + SiteType/SiteSchema (DBF, POSTGRES_CDC)
├── batch/                # Batch aggregate (upload sessions), retention, history
├── upload/               # File upload domain + schema upload
├── error/                # Error logging (partitioned)
├── auth/                 # Client JWT authentication (v1)
├── deviceauth/           # OAuth 2.0 Device Authorization Flow + refresh tokens (Auth V2)
├── device/               # Client API v2 controllers (/api/v1/device/**)
├── comparison/           # File comparison / diff visualization (Myers)
├── plugin/               # Plugin system (Bit BI integration)
├── settings/             # App settings (admin-configurable, app_settings)
├── config/               # Security, cache, async, metrics, OpenAPI configuration
└── shared/               # Cross-cutting concerns (events, exceptions, api routes)

src/main/resources/db/migration/   # Flyway SQL migrations
src/test/java/{contract,integration,[domain]}/
```

## Commands

```bash
./gradlew build                           # Build
./gradlew bootRun --args='--spring.profiles.active=dev'  # Run dev
./gradlew test                            # All tests (unit + contract + integration) — used by CI
./gradlew test -PexcludeIntegration       # Unit + contract only (fast, no Docker) — per-task gate
./gradlew integrationTest                 # Testcontainers integration suite only — before-PR gate
./gradlew flywayMigrate                   # Apply migrations
docker-compose up postgres localstack     # Start dependencies
```

## Architecture

### DDD (Package by Layered Feature)
- **Layers per domain**: `domain/` (aggregate, value objects, repository interface, events) → `application/` (services, schedulers) → `infrastructure/` (`Jpa*` repo impl, S3) → `presentation/` (controllers + `dto/`)
- **Aggregates**: Account, Site, Batch, ErrorLog, Plugin, Comparison, DeviceAuthorization, AppSetting
- **Value Objects**: JwtToken, FileChecksum, SiteCredentials, BatchStatus, SiteType, TableSchema
- **Events**: AccountDeactivatedEvent, BatchStartedEvent, PluginActivatedEvent
- **Repository Pattern**: Interface in domain, JPA in infrastructure

### Authentication
- **Device API** (`/api/v1/device/**`): OAuth 2.0 Device Authorization Flow with access + refresh tokens. It provides authorization and surviving metadata/read operations; ingestion uses Delta gRPC.
- **Retired client API** (`/api/dfc/**`): no controllers or authentication chain remain; requests are denied.
- **Admin API** (`/api/v1/**`): Auth0 OAuth2 (ROLE_ADMIN/ROLE_USER)
- **Plugin API** (`/api/v1/plugins/bit-bi/**`): API key via `X-Plugin-Api-Key` header; per-account rate limiting (Bucket4j token bucket)

### User Types
1. **Admin Users** (ROLE_ADMIN): Pure Auth0 users, NO PostgreSQL Account record
2. **Regular Users** (ROLE_USER): Auth0 + PostgreSQL Account (bidirectional via `identity_provider_user_id`)

### Database Patterns
- **Partitioning**: error_logs, plugin_audit_logs (monthly range)
- **Soft Delete**: isActive flag on accounts/sites
- **N+1 Prevention**: JOIN FETCH in @Query annotations
- **Cursor Pagination**: For large datasets (batches, audit logs)
- **JSONB**: site_schemas, plugin metadata, comparison diffs (Hypersistence Utils)
- **No Spring Cache, no Redis** (#319): reads hit PostgreSQL; `NoSpringCacheConventionTest` refuses a cache annotation or a Redis dependency

### Site Types & Schemas (019)
- **SiteType** (immutable per site): `DBF` (full CSV snapshots, server diffs) | `POSTGRES_CDC` (CSV baseline + JSONL deltas)
- **site_schemas** (JSONB, one per site): columns, types, `primaryKey`, `uniqueKeys`. Required before first batch for CDC sites.

### Business Rules
- One active batch per site (query check)
- Max 5 concurrent batches per account
- 60-minute batch timeout (scheduled task)
- Retention cleanup schedule is configurable by admins (cron via `/api/v1/admin/settings/batch-retention-schedule`)

## Code Style

### Java
- **Records**: Immutable DTOs and value objects
- **Lombok**: `@Getter`, `@NoArgsConstructor` for JPA entities
- **Explicit types**: Avoid `var`
- **Optionals**: Return from repos, avoid in parameters

### Naming
- Controllers: `{Domain}Controller` (client), `{Domain}AdminController` (admin)
- Services: `{Domain}Service` (application layer)
- Repositories: `{Entity}Repository` interface, `Jpa{Entity}Repository` impl
- DTOs: Java records with `fromEntity()` factory methods

### Testing
- **Unit**: Mock dependencies, `shouldDoSomethingWhenCondition()`
- **Integration**: Testcontainers (PostgreSQL + LocalStack)
- **Contract**: MockMvc endpoint verification

## Development Policy

_This file is the single source of dev rules (the spec-kit constitution is intentionally unused/empty). The policy below is **mandatory** and applies equally to humans and AI agents working in this repo._

### Rule 1 — Feature branches
- Every feature is developed on its own branch `feature/NNN-name`, **branched off `develop`**.
- A feature lands via a **Pull Request into `develop`**, merged with **squash** (one feature = one squashed commit on `develop`).
- A feature **must be documented** in `docs/` (a `docs/cr-*.md` change request and/or feature guide). Undocumented features are not merge-ready.
- **Exception — a migration too large for one PR** (#298): it lives in a long-lived `migration/<name>` branch off `develop`. Its tickets carry `` Base branch: `migration/<name>` `` at the top of the body (before the first heading, outside code), branch from, sync with, open their PR against and squash-merge into that branch, and are **closed explicitly** after the merge — `Closes #N` fires only on the default branch, and `scripts/board.sh unblock` frees only tickets whose blockers are closed. `scripts/issue-base.sh <n>` is the one reading of the line; `/task`, `/github-issue` and `/github-issue-runner` call it and **stop** on a refusal instead of assuming `develop`, and `/merge` takes the base from `baseRefName` and requires it to match. The branch lands in `develop` through its own ticket, which decides the merge method. Flyway numbers are one namespace across both branches. A ticket filed from an issue form declares its base by hand after creation — a form body begins with a heading, so the resolver's region is empty and a form field would be silently unread (#310); `Blocked by #N` is read from the whole body and needs no such step. The full rule lives in **`CLAUDE.md`** → Rule 1 and "A ticket's base branch"; this is the condensed mirror.

### Rule 2 — Test-first (TDD), task-by-task, serial
- A feature is split into ordered tasks in **`specs/NNN-name/tasks.md`** (use `/tasks`).
- Work tasks **strictly one at a time (WIP = 1)**. Do **not** start the next task until the current one is committed.
- For each task, follow **test-first**:
  1. **Study** the task and decide the approach/design before writing code.
  2. **Write the test set first** — it expresses the intended behavior and starts **red** (failing).
  3. **Implement**, iterating until **all tests are green**.
  4. **Tests track the decision, not frozen.** If you change the approach mid-task, **delete the obsolete tests and write new ones** — never keep tests that no longer reflect the chosen design.
  5. **Bar:** the task must be **adequately covered** by tests (its behavior, edge cases, and failure modes), and **100% green**.
  6. Commit **one atomic commit per task** (Conventional Commit referencing the task), e.g. `feat(batch): add retention scheduler (T03)`.
- **Gate — per-task tests must be 100% green** before committing (enforced by the pre-commit hook):
  - backend → `./gradlew test -PexcludeIntegration` (unit + contract; fast, no Docker)
  - frontend → `npx tsc --noEmit` (from `frontend/`) + `npm --prefix frontend test`
- "100% green" = **all tests pass**, not 100% code coverage.

### Gates summary
| Gate | When | Must be green |
|---|---|---|
| **Per-task** (commit) | before every commit | `./gradlew test -PexcludeIntegration` (+ frontend `tsc --noEmit` and `vitest` if touched) |
| **Before PR** | before opening the PR | `./gradlew integrationTest` (Testcontainers) |
| **Merge** (PR → develop, or → `migration/<name>` for a migration ticket) | before merge | full CI (`backend-test`) green + automated review |

### Enforcement
- **git pre-commit hook** (`.githooks/pre-commit`) runs the per-task gate and blocks red commits. Enable once per clone: `git config core.hooksPath .githooks`. Bypassing (`--no-verify`) is against policy.
- **CI required checks**: the `backend-test` job (`.github/workflows/ci-cd.yml`, runs `./gradlew test`) must be a **required status check** on PRs to `develop` (configure in GitHub branch protection) — and on PRs to `migration/**`, whose CI triggers exist since #298; branch protection is a human's setting.

### Conventions
- **Spec-driven**: each feature → `specs/NNN-name/` (spec → plan → tasks). Skills: `/specify`, `/plan`, `/tasks`, `/implement`, `/analyze`, `/clarify`. Larger design changes → `docs/cr-*.md`.
- **Conventional Commits**: `feat(scope):`, `fix(scope):`, `chore:`, `ci:`, `docs:`.
- **Migrations (Flyway)**: forward-only, sequential `V{N}__description.sql`; never edit an applied migration; backward-compatible defaults for new NOT NULL columns. Current at **V63**, next is **V64**. `MigrationDocumentationConsistencyTest` derives these values from the migration filenames and guards both agent instruction files against drift; Gradle tracks the docs and migration directory as test inputs, and the pre-commit hook runs the `com.bitbi.dfm.documentation.*` guards, this one included, for any commit touching a path outside its backend, frontend and manifest branches — docs, migrations, scripts, configuration (#342) — while a backend commit runs the whole fast gate instead.
- **Follow-ups**: a finding out of scope first goes looking for an existing ticket on the same **theme** — open and closed, related-but-not-identical included. An open match gets the evidence as a comment, so the ticket grows into one run-sized problem instead of a sibling appearing. A closed match is **never reopened**: a stale observation (the fix is already in `develop`, the worktree is just older) needs nothing at all, and only a true regression — reproducing on current `origin/develop` — gets a new issue linking the old one and the fixing commit. A closed match carrying **`duplicate`** is the exception to "stale": it was closed by another ticket's work, which may still be open (three of the seventeen labelled closes are today), so read the absorber named in its closing comment and look at *its* state — and ask the search for labels, not just titles. Only when the theme has no ticket yet is one filed, framed as the theme (root cause / subsystem), and its body states three things before it is filed — the files it expects to touch, whether it needs a Flyway migration or a `specs/NNN-*` directory, and which open tickets live in those same files ("none found" is valid). `.github/ISSUE_TEMPLATE/task.yml` carries those three as required form fields; a ticket filed with `gh issue create --body` gets no form, so the same sections are written by hand. A keyword search *does* find these tickets — #190 and #200 both open with "SQL regeneration" — but nothing in the process asked anyone to run it, and the colliding pairs surfaced only because somebody read every open ticket in one sitting. A file list makes that check mechanical instead of something somebody has to think to do. `/github-issue-runner` reads those lines at step 2b where they exist, and still re-checks by grep. The full rule, the search method and the reasoning live in **`CLAUDE.md`** → "Follow-ups" and "Every follow-up says what it will touch"; this file is the condensed mirror.
- **Absorbed tickets carry `duplicate`**: closing a ticket folded into another (`folds #NNN`) auto-moves its card to `Done` via project 16's enabled `Item closed` workflow, so `Done` mixes a ticket closed by its own PR with one closed by somebody else's — the 2026-08-19 pass read eight such closes (not all of them; see the census in `CLAUDE.md`), four with the absorber still open, the sharpest #200 (`priority: high`, unfixed) in `Done` under a blocked #190, indistinguishable from #143/#162/#204/#214 whose work really did land. Whoever closes a ticket as absorbed applies the **`duplicate`** label **and** comments naming the absorber and whether it is still open. The label means the durable fact *closed by another ticket's work, not its own PR* — not "still unfixed", a reading the closer cannot know and which decays (#200 was labelled as unfixed and #190 merged the next day) — so every absorbed close is labelled and the absorber's own state answers whether it shipped. The card stays in `Done`: a separate column would be overwritten by that same workflow on every close. `Done` minus `duplicate` is the work that closed on its own merits. Reasoning and the rejected options live in **`CLAUDE.md`** → "A ticket closed as absorbed carries `duplicate`"; this file is the condensed mirror.
- **Closed tickets keep no `status: *` label**: the column is `Done`; the live labels are a state machine for open work. `gh issue list --label "status: in progress"` and `/merge`'s `--label "status: ready to merge"` are read across states often enough that a closed ticket wearing one is a wrong answer (#89 still read in progress a month after it shipped). Every close route strips every `status:*` actually present — query then remove, because `gh issue edit --remove-label` 404s on a label that is not on the issue, which is why `/merge` naming only `ready to merge` + `in review` was the defect. The backstop is `.github/workflows/strip-closed-status-labels.yml` (`issues: closed` + weekly sweep). A scheduled auto-strip is worth having here (the predicate is mechanical) and was declined as a journal guard on #205. Full rule in **`CLAUDE.md`** → "Status lives in two places".
- **Board and GraphQL budget**: 5000 GraphQL points an hour per account, shared by every session. Never `gh project …`; move cards and read the board only through `scripts/board.sh` (`status`/`field` 3 points, `list`/`items`/`sweep` 1 per 100 cards) and read labels, bodies, comments and state through REST (`gh api repos/…`, 0 points). `status: *` labels move only through `board.sh` — a direct label edit leaves the column behind — and a refusal of `board.sh` is a stop, not a manual workaround. Assign before moving a card, re-read the column it prints, retry once. Poll CI with `--interval 60`; read the budget with `scripts/wave.sh budget`, never `gh api rate_limit` (it reports `used: 0` for GraphQL). `scripts/board.sh sweep` finds board drift; `--fix` repairs stale blocks, columns (by label) and closed tickets. Full table in **`CLAUDE.md`** → "GraphQL budget".
- **Parallel runs**: `/wave [N]` runs up to **three** tickets at once with `task-runner` subagents in `.claude/worktrees/<n>-<slug>`, refills freed slots and merges one at a time; `scripts/wave.sh` computes the wave — pool `Backlog`+`Ready`, order by `priority: *`, no two tickets sharing a key from «Что тронет» (file names, `flyway`, `specs`, `proto`, `stand`) — and keeps a journal it verifies against the board. `/github-issue-runner` keeps the Conductor-workspace mode. Details: **`CLAUDE.md`** → "Running several issues at once", `docs/cr-wave-dispatcher.md`.
- **API evolution (strangler)**: add a versioned surface alongside the old one, reusing the same application services; deprecate the old with a sunset, migrate clients, then remove it. Do **not** fork a separate service or duplicate the domain/persistence layer.

## Key Implementation Patterns

### Auth0 Integration
- **Account creation**: Auth0-first with compensating transaction (delete Auth0 user if DB fails)
- **Custom claims**: `https://api.dataforge.com/roles`, `https://api.dataforge.com/accountId`
- **M2M token caching**: 24h TTL with 1h buffer, thread-safe refresh

### Error Handling
```
400 - IllegalArgumentException, validation errors
403 - AccessDeniedException, wrong token type
404 - NoHandlerFoundException
500 - Generic exceptions
```

### Plugin System
- **Plugin interface**: `Plugin.getId()`, `validateConfig()`, `onActivate()`, `onDeactivate()`
- **BitBiPlugin**: SQL generation from CSV uploads, API key auth
- **API key**: Generated on activation, BCrypt hashed, returned once only
- **Audit logs**: All plugin actions logged to partitioned table with JSONB metadata

#### Plugin Action Types
| Type | Description |
|------|-------------|
| `ACTIVATE` | Plugin activated for account |
| `DEACTIVATE` | Plugin deactivated |
| `SQL_GENERATION_STARTED` | SQL generation began for batch |
| `SQL_GENERATION_COMPLETED` | SQL generation finished (includes stats: insertCount, updateCount, deleteCount) |
| `SQL_GENERATION_FAILED` | SQL generation error (includes errorMessage) |
| `SQL_GENERATION_ADOPTED` | This attempt lost the unique claim and adopted the winner's generation (issue #260) |

#### User-Facing Plugin Logs
- **Endpoint**: `GET /api/v1/account/plugins/{pluginId}/logs`
- **Filters**: `siteId`, `from`, `to` (ISO 8601), `page`, `size` (max 100)
- **Frontend**: Logs tab in My Plugins widget (Dashboard) with site filter, date range, page size selector
- **Data**: Action type, success/failure status, error messages, SQL generation statistics, siteId, siteDomain
- **Security**: Excludes sensitive data (IP, user agent, client IDs)

#### User-Facing Batch SQL Status
- **Endpoint**: `GET /api/v1/account/plugins/{pluginId}/batches`
- **Filters**: `siteId`, `page`, `size` (max 100)
- **Frontend**: SQL tab in My Plugins widget (Dashboard) with site filter, page size selector
- **Data**: Batch info, site domain, SQL generation status (isBaseline, hasSql, generationId)

### Bit BI Plugin API Endpoints
| Endpoint | Method | Description |
|----------|--------|-------------|
| `/api/v1/plugins/bit-bi/sites` | GET | List sites for account |
| `/api/v1/plugins/bit-bi/sites/{siteId}/files` | GET | List CSV files for site (for initialization) |
| `/api/v1/plugins/bit-bi/sites/{siteId}/files/{fileName}` | GET | Download CSV file (proxy from S3) |
| `/api/v1/plugins/bit-bi/sql-changes` | GET | Get SQL changes (params: siteId, since) |
| `/api/v1/account/plugins/{pluginId}/logs` | GET | Plugin activity logs (user-facing) |

### Bit BI Plugin Initialization Flow
1. **Activation/Reinit**: `baseline_batch_id` is set to the latest completed batch
2. **Baseline batch**: Client downloads CSV files via `/sites/{siteId}/files` endpoint (no SQL generated)
3. **Subsequent batches**: SQL deltas generated (INSERT/UPDATE/DELETE compared to previous batch)
4. **First batch after activation (no history)**: Becomes the baseline batch automatically

### Global Error Handling (016)
- **Device API**: `POST /api/v1/device/errors` with optional `severity` field (CRITICAL, ERROR, WARNING, INFO)
- **User API**: Auth0 OAuth2 with accountId claim
- **ErrorLog**: severity (enum), isRead (boolean) fields added
- **Dashboard**: GlobalErrorsWidget with unread badge (30s polling)

#### Global Error API Endpoints
| Endpoint | Method | Description |
|----------|--------|-------------|
| `/api/v1/account/errors` | GET | List global errors (params: page, size, unreadOnly) |
| `/api/v1/account/errors/unread-count` | GET | Get unread error count for badge |
| `/api/v1/account/errors/{errorId}` | GET | Get global error details |
| `/api/v1/account/errors/{errorId}/read` | PATCH | Mark single error as read |
| `/api/v1/account/errors/mark-as-read` | POST | Mark multiple errors as read (body: errorIds[]) |
| `/api/v1/account/errors/mark-all-as-read` | POST | Mark all errors as read |

### S3 File Storage
- **Path**: `{accountId}/{domain}/{date}/{time}/{filename}`
- **Plugins**: `plugins/{pluginId}/{accountId}/{siteName}/{datetime}.sql`
- **Retry**: 3 attempts, fixed 1s delay
- **Presigned URLs**: 15-minute expiry for downloads

### Frontend (Feature-Sliced Design)
```
features/{feature}/api/     # API client, queries, mutations
features/{feature}/model/   # Types
features/{feature}/ui/      # Components
widgets/{feature}/          # Container components
pages/{feature}/            # Route pages
```

## Known Limitations

1. Test coverage ~16% (legacy code untested). Note: a jacoco 80% verification task is declared but **not wired into the build gate**.
2. Rate limiting only on the Plugin API (per-account, Bucket4j); no global rate limiting yet
3. S3 single region only
4. In-memory batch counting (not atomic across instances)
5. Basic retry logic (no exponential backoff)

## API Documentation

- Swagger UI: `/swagger-ui.html`
- OpenAPI spec: `/v3/api-docs`

## Active Technologies
- Java 25 (LTS) + Spring Boot 4.1.1, Spring Security 7 (Auth0 OAuth2), Spring Data JPA (Hibernate 7.4), Jackson 3, AWS SDK v2 (S3)
- gRPC + Protobuf (Delta Client v2 ingestion, port 9090) (022-delta-client-v2)
- PostgreSQL 16 (partitioned `error_logs` table), Flyway 12 (016-global-error-handling)
- PostgreSQL 16: `site_schemas` (JSONB), `device_authorizations`, `app_settings` tables (019, Auth V2)
- Migrations current at **V63**; next migration is **V64** (do not reuse numbers)

## Recent Changes
- period-folders-proto-contract: The period-folders wire contract is in `delta-ingestion.proto`
  before any of its behaviour is (issue #413, package П0 of epic #407). The client owns this change
  (dbf-data-extractor#176, CR §4) and its `DeltaWireContractTests` compares its proto with the one
  DFM merged, so the contract has to be on `develop` before the client can pin it — the order of
  #369. The file is the client's text byte for byte (25439 bytes, `git hash-object`
  `b372b0e18173077feab078d771a88d2c7c9d496f`); it adds `SyncFolders` / `ListFolders`,
  `SyncStateResponse.features = 6`, `SchemaRequest.folders = 2`, `SchemaResponse.folder_schema_versions
  = 3`, `SessionStart.folder_key = 7`, `ChangeRecord.folder = 8`, `SessionEnd.per_folder = 4`,
  `ServerError.folder_keys = 5`, `SessionMode.FOLDER_SNAPSHOT = 3` and `ErrorCode` 13–15
  (`FOLDER_REQUIRED`, `FOLDER_RETIRED`, `FOLDER_NOT_LOADED`), and changes no existing field, number
  or type. **The server implements none of it**: the two RPCs answer the generated base's
  `UNIMPLEMENTED`, `features` is never filled (`"folders/1"` waits for П2–П6), and the new fields
  are not read. **One behaviour change, found by the client session**: `onSessionStart` let a mode
  it did not know (`UNRECOGNIZED`) fall past the gap check (DELTA/CONTINUOUS) and the re-baseline
  branch (FULL_SNAPSHOT) and run as an ordinary session, its name stored in `batches.session_mode` —
  and with the new proto, mode 3 would have taken that path under the name `FOLDER_SNAPSHOT` until
  П4. Session modes are now an allow-list (`DELTA`, `FULL_SNAPSHOT`, `CONTINUOUS`); anything else is
  refused with gRPC `INVALID_ARGUMENT` — a status, not a `ServerError`, since no `ErrorCode` names it
  — checked before the epoch guard, `ensureDefaultFolder` and the batch, so a refused session leaves
  nothing behind. The three implemented modes behave as before. The comment on
  `ChangeRecord.row_hash` keeps #373's clauses (never recomputed or verified; match DELETE by `key`;
  empty = older client) — the client restored them in the pinned text. **Tests**: `DeltaIngestionFolderContractOnlyTest` — `FOLDER_SNAPSHOT` and mode value 99
  refused with no event, no batch and no `default` (red before the allow-list), the three modes still
  open, both folder RPCs `UNIMPLEMENTED`, `features` empty. **Not deployed by this ticket**: a
  `deploy-dev/*` tag is a release to Bit BI's production sites (CR §10), and the client's pin is
  recorded as "not deployed at pin time". No REST, DTO, migration (**V64 stays next**),
  `specs/NNN-*`, configuration-key, metric, S3-key or frontend change. See
  `docs/delta-client-v2-guide.md` ("Period folders: every site has the folder `default`"),
  `docs/delta-v2-wire-contract-answers.md` (§13).
- period-folders-site-folders: Every site has period folders, and a site that declared none is the
  folder `default` (issue #410, package П1 of epic #407; CR `documents/cr-period-folders.ru.md` rev. 5
  in quantum-soft-dev/dbf-data-extractor, spec `specs/046-period-folders/`). The epic splits a site's
  data into **Site → Folder → Table** so the Loader can send the current period and its archives
  apart; it lands package by package, one sub-ticket and one PR each, under one rule: for a site with
  the single folder `default` nothing a client sees changes. П1 changes nothing observable.
  **V63** adds `site_folders` (PK `(site_id, folder_key)`, key `^[a-z][a-z0-9_]{0,15}$`, role
  `CURRENT`/`ARCHIVE`, status `ACTIVE`/`SOURCE_UNAVAILABLE`/`RETIRED`, load state `PENDING`/`COMPLETE`,
  `ordinal` as a checked uint32, `schema_version`, `generation`, `last_full_session_seq`,
  `display_name` NULL until a Loader declares one; a partial unique index keeps one `CURRENT` among
  the non-retired folders; a retired folder is never current and carries `retired_at`; rows are never
  deleted, which is what forbids reusing a key; `ON DELETE CASCADE` from `sites`) and
  `site_sync_state.legacy_folder_key` / `checkpoint_legacy_folder_key` (default `default`, unmapped
  until П11). **The backfill** gives `default` to every site with history — applied or checkpointed
  seqs, segments, batches, checkpoints or a schema — with its load state read from `site_sync_state`
  alone (`COMPLETE` when something was applied or checkpointed and no re-baseline is pending), never
  from a `FULL_SNAPSHOT` batch, which retention removes; `last_full_session_seq` is the current
  epoch's last completed snapshot while that batch exists, else 0. **The second path**: an old
  Loader's first request — a `SubmitSchema` with tables, or any `SessionStart` past the generation
  guard — calls new `SiteFolderService.ensureDefaultFolder`, one native statement that creates
  `default` (`CURRENT`, `ACTIVE`, `PENDING`) only when the site has no folder at all, so concurrent
  first requests create one row and a site with folders (even only a retired one) is left alone;
  `GetSyncState` creates nothing. The aggregate lives in `site/` (`SiteFolder`, `SiteFolderId`,
  `FolderRole`, `FolderStatus`, `FolderLoadState`, `SiteFolderRepository`, `JpaSiteFolderRepository`).
  **Not done here, by plan decision 7**: nothing moves a folder's state yet (commit → `COMPLETE`, wipe
  → `PENDING`, schema version); П3 and П6 move them and re-derive them in their own migrations from
  the same source. **Tests**: `SiteFoldersMigrationIntegrationTest` (V63 on a database of its own:
  applied, retention-pruned, re-baseline-pending, checkpoint-only, legacy-batch and schema-only sites,
  no folder without history, every constraint, cascade), `SiteFolderServiceIntegrationTest` (values,
  idempotence, a site with only a retired folder left alone, eight concurrent first requests → one
  row, read mapping), `DeltaIngestionDefaultFolderContractTest` and the `SubmitSchema`/`GetSyncState`
  contract tests. **Mutation-proven**: dropping `NOT EXISTS` reddens the retired-folder case (the
  one-current index alone would have hidden it); dropping the epoch or re-baseline condition reddens
  the backfill; dropping either ingestion call reddens its contract test. No REST, gRPC, proto, DTO,
  configuration-key, metric, S3-key or frontend change; **V63 is taken, V64 is next** (#405 renumbers
  if it lands later). See `docs/delta-client-v2-guide.md` ("Period folders").
- checkpoint-after-full-session: A checkpoint is built right after every full session, not only at
  night (issue #408, spec `specs/045-checkpoint-after-full-session/`; Bit BI asked for it after the
  v2 contract's decision 4, which said "the snapshot is the nightly checkpoint only"). A v2 consumer
  starts from `/snapshot` and waits while `checkpointSeq = 0`, so every new site, re-baseline and
  first load after a wipe used to wait up to a day. **The request is durable and committed with the
  session**: **V62** adds `site_sync_state.checkpoint_due_seq` / `_epoch` / `_at` / `_attempts` /
  `_retry_at` (a check constraint keeps the first three together, a partial index serves the sweep),
  and `DeltaSessionCommitTransaction` asks new `CheckpointDueService` to write the session's last seq
  and the baseline epoch its reset opened, after the watermark, for every commit with
  `rebaseline = true` that recorded a segment (tail or published provisional). An empty full session
  writes none and clears; DELTA/CONTINUOUS write none; both resets clear it (`SiteSyncState`, mapped,
  `@DynamicUpdate`, every writer of these columns under the row lock). V62 backfills a request for
  sites still at pointer 0 with committed segments: the last seq of the batch holding the first one.
  **Cleared by whichever build covers it**: `DeltaSyncStateService.recordCheckpoint` (always inside
  `CheckpointEpochGuard`) clears a request of the same epoch with `forSeq <= pointer` in the pointer
  write and times the wait after commit. **Served in the background** by new
  `CheckpointDueDispatcher` — one daemon thread per replica, woken `AFTER_COMMIT` by
  `CheckpointDueRecordedEvent` and by a `delta.checkpoint.due.sweep-ms` tick (60 s; `initial-delay-ms`
  0): oldest request first, `CheckpointSiteClaim.runIfFree` + `buildCheckpoint(site, mayWait=false)`,
  then settle. A held claim, a deferral, a discarded build (a stale-epoch request is dropped) and a
  shutdown spend nothing; a build that throws or returns short of `forSeq` spends one attempt and a
  durable pause (`delta.checkpoint.due.retry-delay-seconds` 60, doubled to 64x), recorded only against
  the request it read, plus the #224 abort; after `delta.checkpoint.due.max-attempts` (7) one ERROR and
  `delta.checkpoint.due.given-up`, and the night still serves it. Both keys refused below 1 by name.
  `delta.checkpoint.due.enabled` (default true) is the rollback, and is **off under test** so a snapshot
  one class commits does not start builds in every cached context; `CheckpointAfterFullSessionIntegrationTest`
  turns it on and drives `drainNow()`. **Visible**: Bit BI v2 `/state` gains `historyEmpty` (false while a session uploads) and, while a
  request of the current epoch stands, `checkpointPending {forSeq, since, state: queued|building}`
  (absent otherwise; `building` = a live claim); `DeltaSyncStateResponseDto.checkpointDue {forSeq,
  since, attempts, retryAt}` on both projections, and the Delta Sync tab says *queued* instead of the
  next cron. Meters `delta.checkpoint.due` (gauge), `delta.checkpoint.due.wait` (timer),
  `delta.checkpoint.due.given-up` (counter), all from startup. **Parquet**: `ParquetCheckpointWriter`
  sets writer version `PARQUET_1_0` explicitly (Bit BI's decoder reads no page v2 and no DELTA
  encodings), pinned by a test reading the encodings of a written file (red under `PARQUET_2_0`). The
  5-million-rows-per-file limit of Bit BI's decoder is recorded, not enforced (decision 4 of the plan).
  Guard inventories take the new tick (`COORDINATED`, `HANDOFF`) and thread (**37**). Decision 4 of
  `docs/cr-bitbi-parquet-plugin.md` and the consumer protocol are amended. **Tests**: `SiteSyncStateCheckpointDueTest`,
  `CheckpointDueServiceTest`, `CheckpointDueDispatcherTest`, `CheckpointDueMetricsTest`,
  `DeltaSessionCommitServiceTest`, `DeltaSyncStateServiceTest`, `BitBiV2QueryServiceTest`,
  `BitBiV2ApiContractTest` (bodies whole), `DeltaSyncStateRestContractTest`, `ParquetCheckpointWriterTest`,
  frontend `SyncStateShell`/`types` tests, and on PostgreSQL + LocalStack
  `CheckpointAfterFullSessionIntegrationTest` (request → published checkpoint at its seq, #374 tail,
  rollback, DELTA, empty, any build clears, busy claim, backoff in the row, stale epoch) and
  `CheckpointDueMigrationIntegrationTest` (V62 backfill on a database of its own). One REST field
  each on `/v2/.../state` and the sync-state DTO, one Zod field; no gRPC or proto change; **V62 is
  taken, V63 is next**. See `docs/delta-client-v2-guide.md` ("A checkpoint right after every full
  session"), `docs/bitbi-integration.md` ("GET .../state").
- egress-streaming-claim-lease: A segment too large for the heap no longer crash-loops every replica
  (issue #404, the test deployment's outage of 01–02.11.2026: 13½ hours of 502s). A DELTA session is
  one segment however large it grows, and `fyt-with-hash` wrote one of 289 MB raw. Three defects
  lined up. **Egress held the segment in heap**: `readRecords` built a list, egress copied it per
  table and `toDeltaParquet` rendered each file into a `byte[]`. It now streams through
  `ChangelogSegmentService.forEachRecord` into `DeltaParquetWriter.writeBatchDeltaParquet`, 038's
  file-backed writer, with one scratch file per table from one shared pass (two with a decimal
  envelope), and uploads from disk (new `S3CheckpointStorage.uploadDelta(..., Path)`). At most new
  `delta.egress.table-writers` (8, refused below 1 by name) tables are open at once, review round 2:
  a writer per table bounds the heap by the table count instead (87 x 16 MiB x two workers is past
  the heap). A segment with more tables is read once per group, and each group's files are uploaded
  and deleted before the next opens: the #292 `snapshot-writers` trade. The tables
  come from the segment's stats; a segment without stats costs one extra streamed pass. Files go to
  `delta.batch-parquet.temp-dir` under `delta.batch-parquet.max-temp-bytes` with the prefix `egress-`,
  which the orphan sweeper knows. They are charged as new `ParquetScratchBudget.EGRESS_SEGMENT`
  (`delta.parquet.scratch.refused{writer=egress_segment}`, registered at zero) on the batch side of
  the #193 reserve. A scratch refusal or disk error (`FileWriteFailure.storage`) fails the whole
  segment so it is deferred, since skipping the table would mark it egressed without its file; a
  render failure or a file past its ceiling is still the poison-table skip. The Bit BI SQL strategy
  streams the same way, and `readRecords` is deleted so neither path can return to a list.
  `toDeltaParquet` survives package-private as the renderer tests' wrapper over the file writer.
  **Two workers took one segment**: the read's `FOR UPDATE SKIP LOCKED` lock ends with its own
  transaction (#164), so both workers and every replica rendered the same head. **A crash spent no
  attempt**: `catch (RuntimeException)` misses an `OutOfMemoryError`, a liveness kill reaches no
  code, and the segment went first to the next process. **The claim now spends the attempt and takes
  a lease before any work**, in both queues: `leaseEgress` / `leasePluginSql` increment the count and
  set the retry time to the lease's end, conditional on the count the read saw (one of two readers
  wins, the other moves on). `deferEgress` / `deferPluginSql` no longer increment: they move the
  retry time, scoped to the claimed count. New `releaseEgress` / `releasePluginSql` hand a claim back
  (count down, retry cleared) for a shutdown (#162) and a pod-level SQL refusal (#261). An `Error` is
  still not caught, deliberately, because the lease already did the work. The lease is new
  `delta.egress.claim-lease-seconds` / `plugin.sql-generation.delta-claim-lease-seconds` (600, refused
  below 1 by name), or the attempt's retry delay when longer (`QueueRetryBackoff.leaseUntil`), so a
  segment that keeps killing its process backs off as one that throws does. **A kill moves no
  counter** (review round 1 caught the first wording promising the poisoned report): the deferral
  counters see only caught failures. New gauges `delta.egress.segments.poisoned.pending` and
  `sql.generation.delta.segments.poisoned.pending` (`PoisonedSegmentMetrics`) count pending rows at
  or past the poison threshold however the attempts were spent, and a claim that takes such a
  segment again logs a WARN naming it, the one line a kill loop leaves.
  **Cost, stated**: a pod killed mid-work leaves its claims held for up to the lease.
  `sql.generation.claims.lost` should now sit near zero; a steady rate means the lease is shorter
  than the generations. **Not done**: the SQL text of a batch is still built in heap, and nothing
  bounds a DELTA segment at ingest. **Tests**: `DeltaEgressServiceTest` (stream, one pass with stats,
  scratch empty after, scratch refusal fails the segment, lease before work, lost lease, `Error`
  leaves the lease, deferral and release by claimed count), `DeltaSqlQueueServiceTest` (lease, lost
  lease, `Error`, release on shutdown and pod-level refusal), `QueueRetryBackoffTest`, and on the
  real statements `DeltaEgressQueueIntegrationTest` and `DeltaSqlQueueRepositoryIntegrationTest`
  (one of two leases wins, a leased head is offered to nobody, deferral spends nothing, release
  returns the attempt, none of them touch a processed row). No REST, gRPC, proto, DTO, migration
  (**V62 stays next**; the attempt and retry columns are V55's), `specs/NNN-*`, S3-key or frontend
  change; three configuration keys, two gauges and one metric tag value added. The temporary cluster workaround
  (6Gi, `DELTA_EGRESS_MAX_CONCURRENT=1`) can be removed once this is deployed. See
  `docs/delta-client-v2-guide.md` ("A segment that kills its process does not kill the next one").
- bitbi-v2-pilot-runbook: The Bit BI v2 pilot on `fyt-new` has a runbook,
  `docs/bitbi-v2-pilot-runbook.md` (issue #389, phase 3 of `docs/cr-bitbi-parquet-plugin.md`, linked
  from its status line, plan and ticket table). Documentation only, and **only half of #389**: the
  deploy by `deploy-dev/*` tag, the seven nights and BitBi's written confirmation are a person's
  steps, so the PR says `Refs #389` and the ticket stays open. Written against what #386–#388
  shipped (the `epoch` parameter of `/changes`, the `ready|abandoned|missing` manifest, the 039
  requeue and its 409 when the segments are gone, #244). **Before the start**: v2 and V61 on the
  running image; `DELTA_PARQUET_ROW_GROUP_BYTES=8388608` in the dev overlay **and in the running
  pod**, since `forge-config` is consumed through `envFrom` and applying it restarts nothing (#385);
  the row groups of the snapshot BitBi will load, read from the file's footer; `_row_hash` on every
  row and unique per table (a table without it needs one re-baseline, CR decision 8, a person's
  call); `track_duplicates` off and the extractor's frequency, both site-side. **Every morning**:
  the exported PromQL names — counters as `sum(increase())`, the two database-backed gauges
  (`delta_batch_parquet_queue`, `delta_checkpoint_tables_given_up`) as `max`, since every pod reports
  the same server-wide count and `sum` would multiply it by the replica count — with the caveat that
  no meter has a site tag (the dev server holds other sites), so the WARN/ERROR line found by site id
  in the JSON logs is what attributes a moved number; the logs are read at WARN every morning, since a
  checkpoint build that throws on S3/JDBC/scratch is a WARN `Checkpoint build failed for site …` and
  moves no `builds.aborted` (only its four permanent kinds do; an unresolved S3 denial is
  `Skipping site … this tick` and `delta_s3_read_denied_total`), and none of it reaches the Delta
  Sync tab, which records an abort only at pointer 0; an advancing build rewrites every table's
  snapshot, so a 16 MiB row group on `nsfwork` after one is a failed check; the v1 side's `sql_generation_*` beside the v2 one, because the
  comparison is v2 against v1 on this server and a v1 loss reads as a divergence; what BitBi send
  (per table: both row counts, both checksums, the v2 watermark, the last v1 generation); a
  comment template for #389. **A night counts** when every difference has a named cause that is not
  a v2 defect; an unexplained one resets the count to zero, and so — by the strict reading of
  "seven nights in a row" the runbook defaults to — does a lost night (a halt and reload, or no
  comparison); relaxing that is left to the person running the pilot. **Explained causes recorded**: lag between the
  two consumers; `overflow` decimals (Parquet NULL since #382; on a DBF table, where every column
  is key, v1 skips the whole record since #393); v1's `unrepresentable_key` skips; a v1 mirror older than #370; DBF duplicates collapsed by the client.
  **Playbooks**: a non-`ready` table (abandoned → `lastError`, requeue; missing → no schema, a lost
  enqueue inside #380's horizon, or a server-ended batch; neither repairable → reload after the
  checkpoint passes it); an epoch that moved or a `full_snapshot` applied without clearing; a
  difference by `_row_hash` (NULL hashes, duplicated hashes from a straddling `continuous` batch,
  `track_duplicates`). The last section is the template for the other four sites (phase 4, not
  scheduled). No code, test, REST, gRPC, proto, DTO, migration (**V62 stays next**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change.
- bitbi-key-overflow-skip: A Bit BI record whose key holds a decimal too wide for any Parquet column
  is skipped instead of addressing a baseline row it cannot match (issue #393, left open by #382).
  Since #382 a value needing more than `ParquetSchemaMapper.MAX_DECIMAL_PRECISION` (38) digits at its
  column's scale — a DBF exponent token, `.12E+40` in `numeric(7,2)` — is NULL in every Parquet
  artifact (`reason=overflow`), while `/sql-changes` still carried it. On a keyless table (the DBF
  norm: the whole row is the key) the baseline row from the checkpoint `snapshot.parquet` holds NULL
  in that cell, so `WHERE qty = 1200…0` matched nothing and the mirror kept a deleted row or
  collected a duplicate. **The #233 rule, extended to a third reason**: `unaddressableKeyReason`
  skips such a record (INSERT included — it would create a row the stream never addresses again) on
  the existing untagged `sql.generation.delta.records.skipped.unrepresentable_key`, with a WARN
  naming the column and the cap. **Rejected**: rendering the key cell `IS NULL` to match the
  baseline — since #370 that reaches every row whose cell really is NULL, the reason #215's skip was
  rewritten. **Data cells are untouched**, the owner's #382 decision ("SQL not affected"), unlike
  #240's NaN, which follows Parquet to NULL. **One predicate, not a second copy**: new public
  `ParquetSchemaMapper.overflowsParquetDecimal(pgType, Value)` builds the field type the writers
  build (a bare `numeric` and a scale above 38 are text and never overflow; a declaration Avro
  refuses, or a bool/bytes value, answers false rather than poisoning the batch), converts the value
  through `ParquetCheckpointWriter.toBigDecimal` (now package-private) and compares at the column's
  scale with the writers' HALF_UP against the cap (`exceedsDecimalCap`) — the `rendersAsParquetDecimal`
  precedent of #233. The writer keeps its own comparison, so the agreement between the skip and the
  NULL is held by `theOverflowPredicateAnswersExactlyTheCellsTheWriterWritesNull`, not by
  construction. **What the skip leaves**: a baseline row whose key cell is NULL stays in the mirror
  frozen (its later UPDATE/DELETE skipped, so a row the source deleted remains), and a reinit reloads
  the same `snapshot.parquet` and brings the NULL back — only correcting the source data or the
  declared type repairs it; only a row inserted after the baseline is absent. **Tests**: `DeltaSqlGenerationStrategyTest` through the strategy (the #263
  lesson) — keyless DELETE, UPDATE and INSERT with `.12E+40` and a DELETE with `1.2E39` as a
  `double_value` skipped and counted four times, a 38-digit key still addressed, an overflowing data
  cell still rendered; `ParquetCheckpointWriterTest` writes thirteen cells, each in its own column,
  through the real writer and requires the predicate to answer true exactly where the cell comes
  back NULL (decimal, double and string wire cases, a declared `numeric(50,2)`, HALF_UP at
  `numeric(38,0)`, an int at `numeric(38,30)`, text-typed columns), plus every non-overflow cell
  answering false. **Mutation-proven**: without the strategy branch the strategy test is red (all
  four statements emitted); `>` made `>=` in the cap reddens both (the 38-digit control). No REST,
  gRPC, proto, DTO, migration (**V62 stays next**), `specs/NNN-*`, configuration-key, metric-name,
  S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("A value too wide for any decimal
  column") and `docs/bitbi-integration.md` ("A Key Value Too Wide for the Baseline").
- bitbi-v2-changes-feed: Bit BI plugin v2 has its changes feed —
  `GET /api/v1/plugins/bit-bi/v2/sites/{siteId}/changes?epoch=&afterSeq=&cursor=&size=` (issue #388,
  phase 2 of `docs/cr-bitbi-parquet-plugin.md`). A row is a **batch** of the site's **current**
  epoch — not `IN_PROGRESS`, at least one recorded segment — with `epoch`, `batchId`, `sessionMode`,
  `firstSeq`/`lastSeq`, `readyAt` and a manifest of every table it touched (`table_stats` ∪ artifact
  rows): `ready` with a fileId and the file's rows, `abandoned`, `missing`. **Order is
  `(started_at, id)`, never `ready_at`**, and the feed ends before the first batch with a table
  `PENDING`/`BUILDING`/`FAILED` or still owed its work rows (`AWAITING_ENQUEUE`, #380's text and
  horizon, read through new `BatchParquetFinalizationService.enqueueHorizon()`) — without the second,
  every batch would read all `missing` between its commit and its `AFTER_COMMIT` enqueue. A session
  the server ended after committing seals is listed with every table `missing`, so the epoch's seq
  has no silent hole. **V61** adds `batches.baseline_epoch`, written by a targeted update
  (`BatchRepository.storeBaselineEpoch`, mapped read-only on `Batch`) with each recorded segment,
  after the re-baseline reset, so a FULL_SNAPSHOT carries the epoch it opened; the backfill stamps
  the current epoch's batches (no completed FULL_SNAPSHOT of the site started after them) and leaves
  the rest NULL, and a NULL is read by the same rule, which covers batches a pre-V61 pod commits
  during the rollout. The feed reads that boundary — the site's latest completed FULL_SNAPSHOT —
  once per request through V61's partial `idx_batches_site_completed_snapshot` and walks the epoch
  from there, reading at most a page plus one listed batch past the consumer and passing over the
  unlisted ones (review rounds 1–2: a per-row subquery over the whole site took 46 s on 30 000
  batches, now tens of ms depending on the machine, mostly the page's manifest); `idx_batches_site_last_seq` serves
  a poll from a watermark. **Rejected**: deriving the epoch by that rule alone — an operator deleting a
  FULL_SNAPSHOT batch would relabel the discarded history as current. **Decided while working**:
  `afterSeq` is read within the consumer's epoch, so the feed takes an `epoch` parameter beyond the
  promised signature — a wipe restarts seq at 1, and an `afterSeq` of a discarded epoch would skip
  the new `full_snapshot`; another epoch starts the feed at the current epoch's beginning, and
  `afterSeq > 0` without `epoch` is 400. Cursor `BitBiChangesCursor` (opaque `(started_at, id)`,
  bound to the site — another site's is 400); page 1–200, default 50; one `REPEATABLE READ` read.
  New `fileId` kind **`bp1:<siteId>:<batchId>:<table>`**; `/files` resolves it to the `READY`
  artifact of a batch in the current epoch (no HEAD; the row is the authority). From the review of
  #396: both kinds are pinned by a literal wire form, `decode` accepts only the spelling `encode`
  writes, and `/snapshot` lists a table no checkpoint id can carry (`/` in the name) as `missing`
  instead of failing with a 500. **Tests**: `BitBiV2ChangesIntegrationTest` (real SQL: order against
  reversed publication, manifest, the three unfinished statuses, the #380 gate, never-queued and
  server-ended batches, running/empty not listed, stamped and unstamped epochs, `afterSeq` with a
  straddling CONTINUOUS batch, a stale epoch, cursor paging, foreign cursor/account, `bp1`
  resolution), `BatchBaselineEpochMigrationIntegrationTest` (backfill on a database of its own),
  `DeltaSessionCommitTransactionIntegrationTest` (a real re-baseline stamps the epoch it opened),
  `BitBiV2ApiContractTest` (bodies whole, 400s, 404, 401/429 over the new route, a `bp1` redirect),
  `BitBiFileIdTest`, `BitBiChangesCursorTest`, `BitBiV2FileServiceTest`, `DeltaSessionCommitServiceTest`,
  `BatchLifecycleServiceTest`. **Mutation-proven**: ordering by `ready_at` reddens six feed cases
  (the order one among them); dropping the head of the queue reddens two; a horizon no batch is
  inside reddens the #380 case; dropping the NULL rule and ignoring the stamp each redden the epoch
  case; a failed snapshot counted as a reset reddens two migration cases; a lax `decode` reddens
  seven. **V61 is taken, V62 is next.** No gRPC, proto, existing DTO, configuration-key, metric,
  S3-key or frontend change. See `docs/bitbi-integration.md` ("GET .../changes") and
  `docs/cr-bitbi-parquet-plugin.md` (decisions 23–28).
- bitbi-v2-snapshot-files: Bit BI plugin v2 serves its snapshot and its files —
  `GET /api/v1/plugins/bit-bi/v2/sites/{siteId}/snapshot` and `GET /api/v1/plugins/bit-bi/v2/files/{fileId}`
  (issue #387, phase 1 part 2 of `docs/cr-bitbi-parquet-plugin.md`, spec `specs/044-bitbi-parquet/`).
  v1's `/sites/{siteId}/files` proxies every byte through the heap and, during the 02:00 build,
  mixes two builds (BitBi's question 55); v2 does neither. **`/snapshot` is one seq for every
  table**: the checkpoint pointer `/state` answers as `checkpointSeq`, with the `epoch`. A build saves
  each table's row at the new seq before it moves the pointer, and a build that stops part way (a
  scratch refusal, a shutdown) leaves the rows like that until the next night, so answering 409 in
  that window would have meant up to a day without a snapshot. Instead a row ahead of the pointer is
  answered from the object at the pointer, which the orphan sweep keeps (`seq >= pointer`, #158) —
  one HEAD per such table, only while rows and pointer disagree. A table with nothing at the pointer
  (given up #149, a row below the pointer, a table first seen by the running build) is
  `status: missing`, `fileId: null`, never left out; pointer 0 lists no tables, and v2 does not serve
  v1's historical-CSV fallback. **`fileId` names a version, not a row**: base64url (no padding) of
  `ck1:<siteId>:<epoch>:<seq>:<table>` (new `plugin/domain/BitBiFileId`), the key derived by new
  `S3CheckpointStorage.snapshotKey` — the function `uploadParquet` now writes with — because the
  `checkpoints` row is reused and rekeyed by every build. The epoch is in it because a wipe or a
  re-baseline restarts seq and the same key can later hold other data. Unsigned, deliberately:
  resolution re-checks ownership, the current epoch, the table's row and the object's presence, so a
  forged id reaches nothing a valid one of the same account could not, and no secret is added. #388
  adds a second kind beside `ck1`. **No table, so no migration (V61 stays #388's).** `/files` answers
  302 to a presigned URL valid 60 s (`S3PresignedUrlService`, path-style already), `Cache-Control:
  no-store`; one 404 body (`File not found: <fileId>`, handled in the controller) for an id never
  issued, another account's, a discarded epoch, a table with no row, an object retention or the
  orphan sweep removed; 503 (the existing `CheckpointStorageException` handler) when storage cannot
  say. The call spends a rate-limit token; the download does not touch the server. **No S3 inside a
  transaction** (#164): new `BitBiV2FileService` does HEAD and presign after
  `BitBiV2QueryService.snapshotSource` / `isResolvable` (read-only) return. v1's
  `CheckpointFileQueryService` is not used — its 403 and its fallback are not v2's contract. CR
  decisions 19–22. **Tests**: `BitBiFileIdTest`, `BitBiV2FileServiceTest` (the build window, given
  up, behind the pointer, undecidable storage, pinned after the next build, epoch, foreign, gone),
  `BitBiV2ApiContractTest` (`/snapshot` body whole through `WireJson`, 302 with `Location` and
  `no-store`, 404 bodies, 401/429 on both routes, 503), `S3CheckpointStorageUploadTest` (derived key
  = written key) and `BitBiV2SnapshotFilesIntegrationTest` on LocalStack (the presigned URL opens the
  listed bytes before, during and after a build; 404 once the object is deleted, after a real wipe
  even when the new epoch reaches the same seq, and for another account's key). **Mutation-proven**:
  listing a row's own seq instead of the pointer reddens three unit and both window integration
  cases; dropping the epoch check reddens its unit case and the wipe case; skipping the presence
  check reddens three unit/contract cases and the pinned integration case. Two REST routes and one
  DTO added; no gRPC, proto, migration (**V61 stays next**), `specs/NNN-*`, configuration-key,
  metric, S3-key or frontend change. See `docs/bitbi-integration.md` ("Bit BI API v2").
- bitbi-v2-read-surface: Bit BI plugin v2 has its first routes — `GET /api/v1/plugins/bit-bi/v2/sites`,
  `/sites/{siteId}/state` and `/sites/{siteId}/schema` (issue #386, phase 1 part 1 of
  `docs/cr-bitbi-parquet-plugin.md`, which this change commits; spec `specs/044-bitbi-parquet/`).
  BitBi had built and deployed a v2 consumer against the CR and found nothing to call. **A second
  surface of the same plugin, not a fork**: the same `bit-bi` activation and `X-Plugin-Api-Key`, no
  mode, and the per-account bucket v1 uses (v1 and v2 calls draw from one); new
  `BitBiV2ApiController` over new `BitBiV2QueryService`, which composes `SiteRepository`
  (`findActiveByAccountId` for the list, `findByIdAndAccountId` for ownership),
  `DeltaSyncStateService.getSyncState` and `SiteSchemaService` (one public method added,
  `tableSchemasOf(SiteSchema)`, so a caller reads the version and the tables from one row). No
  per-consumer state is read. **No security change**: since #384 the plugin key owns the whole
  `/api/v1/plugins/bit-bi/**` namespace, so the routes needed only their controller. **Decisions the
  ticket asked to confirm or left open, recorded as CR decisions 13–18**: `epoch` is
  `site_sync_state.baseline_epoch` (moved by a wipe *and* a re-baseline, never sent to the client —
  `generation` does not move on a re-baseline, so it is not the epoch); `schemaVersion` in `/state`
  and `/schema` has one source, `site_schemas.schema_version`, because the copy in
  `site_sync_state` is written by a second transaction after the upsert and the two endpoints could
  disagree about one schema for that window; a site of another account is **404** with the body of
  an absent one (`SiteService.SiteNotFoundException`, "Site not found: <id>"), where v1 answers 403;
  `identity` is `row_hash` for an empty declared `primaryKey` (every DBF table) and `primary_key`
  otherwise, new `plugin/domain/RowIdentity`, derived and not stored; tables are sorted by name,
  since JSONB keeps no key order; a 429 carries `Retry-After` **and** the standard error body (v1's
  JSON routes answer an empty one); a deactivated site of the key's own account is not listed but
  still answers `/state` and `/schema`, as v1's `/files` does. **Tests**: `RowIdentityTest`;
  `BitBiV2QueryServiceTest` (the real `SiteSchemaService` over a stubbed `site_schemas` row);
  `BitBiV2ApiContractTest` — the **production** `SecurityConfiguration` on a real Tomcat (the
  harness of `ProductionSecurityChainTest`, the #384 lesson: MockMvc and `TestSecurityConfig` could
  not see that 403) with the real controller and services, every body pinned whole with `WireJson`,
  401 without a key and with an unknown one, 404 on a foreign site and on an unknown `/v2` path,
  429 with `Retry-After`; `ProductionSecurityChainTest` moves its "unknown v2 path" rows from
  `/v2/sites` (now a route) to `/v2/unknown`; `BitBiV2StateIntegrationTest` (Testcontainers) — the
  epoch over a real `DeltaSiteWipeService.wipe` and a real `DeltaRebaselineService.reset`, with
  `generation` shown not to move on the re-baseline, a key rotated away and an activation
  deactivated (401 through the real `PluginApiKeyService`), identity from a schema stored through
  `upsertSchema`, a foreign and an absent site against the real repository. **Mutation-proven**:
  `epoch` read from `generation` reddens three tests (unit, contract, integration); ownership by
  `findById` alone nine; `schemaVersion` from the sync state one; identity always `row_hash` two;
  the rate-limit check removed three. The bodies are the guide's examples
  (`docs/bitbi-integration.md`, "Bit BI API v2"), and its key-status table now says 403 is v1 only.
  Three REST routes and three DTOs added; no gRPC, proto, migration (**V61 stays next**, taken by
  #388), configuration-key, metric, S3-key or frontend change.
- oauth-anonymous-401: An anonymous request to the Auth0 chain answers 401 on a real server, and an
  unknown path under the Bit BI plugin namespace answers by the key (issue #384, measured on
  `test.dfm.bitbi.io`: every anonymous `/api/v1/**` request was an empty **403**, and BitBi read the
  403 of a not-yet-shipped `/v2/sites` as "key accepted, v2 forbidden"). **The cause was established,
  not assumed**, by reproducing the deployed table on the production `SecurityConfiguration` in an
  embedded Tomcat: the Order 5 entry point calls `response.sendError(401)`, the container forwards
  that to `/error`, `/error` matches no `/api/v1/**` chain and lands on the Order 8 default chain,
  whose `anyRequest().denyAll()` answers the anonymous **ERROR dispatch** with
  `Http403ForbiddenEntryPoint` — the 403 overwrites the 401. A garbage bearer kept answering 401 only
  because `BearerTokenAuthenticationEntryPoint` uses `setStatus`, and the plugin-key chain because its
  filter writes its own response; neither forwards to `/error`. Not specific to Spring Security 7
  (#302): authorizing every dispatch type is Spring Security's behaviour since 6.0. **Why no test
  saw it**: every security test drives MockMvc, which performs **no error dispatch** (a `sendError`
  is just the status it reports), and on top of that runs `TestSecurityConfig`, since
  `SecurityConfiguration` is `@Profile("!test")` — so not even a MockMvc test of the real class would
  have been red. **Fix**: the default chain permits `DispatcherType.ERROR`, so `/error` renders the
  status the original chain chose (Boot's error JSON); a direct `GET /error` is a `REQUEST` dispatch
  and stays denied. Access-denied 403s are unchanged (a ROLE_USER on an admin route is still 403).
  **The device chains had the same hole and close with it**: Order 0 (`/device/verify`) and Order 1
  (`/api/v1/device/**`) end in `sendError(401)` too, so a missing or expired device access token
  reached the client as 403, while `docs/device-flow-client-guide.md` tells a client to refresh on
  401 — after this a device client gets the documented 401.
  **Decided on the ticket's open question**: the plugin chain owns the namespace
  `/api/v1/plugins/bit-bi/**` minus `/activate` and `/deactivate` (Auth0, `PluginController`), not a
  list of today's routes — new `BitBiPluginApiPaths.KEY_AUTHENTICATED`, one `RequestMatcher` read by
  the plugin chain's `securityMatcher`, the Order 5 `denyAll` (both in `SecurityConfiguration` and
  `TestSecurityConfig`) and `PluginApiKeyAuthenticationFilter.shouldNotFilter`, which replaces three
  hand-kept route lists. An unknown path is 401 without a valid key and **404** with one, and #386
  adds its v2 routes with a controller alone; the price is that a new **Auth0** route under that
  namespace must be added to the exclusion, or it will demand a plugin key. `TestSecurityConfig`
  takes both changes so the copy does not drift. **Test**: `ProductionSecurityChainTest` (fast gate,
  no database) boots the production class on a random port with only the web, MVC, error and
  security auto-configurations and stubbed services behind the three filters, and drives it over
  real HTTP; `SecurityFilterAutoConfiguration` is the load-bearing import, since it registers the
  security filter for the ERROR dispatch as the application does. The harness is a plain
  `@Configuration`: a `@SpringBootConfiguration` in that package was found by
  `SecurityFilterChainTest`'s upward search and booted instead of the application; and it pins its
  own profile as an inlined property, because CI exports `SPRING_PROFILES_ACTIVE=test`, under which
  the production class does not exist (the first CI run failed every case that way). Red first on
  develop in every row of the deployed table. **Mutation-proven**: dropping the ERROR permit
  reddens the seven anonymous OAuth cases, the three device cases and the activation case;
  restoring the route list reddens the two
  valid-key-404 cases and the Auth0-token case; dropping `/activate` from the exclusion reddens the
  activation case. `docs/bitbi-integration.md` gains what each status says about a key (401 / 404 /
  403 / 429) and corrects "a deactivated key returns 403" — it answers 401. No REST route, gRPC,
  proto, DTO, migration (**V61 stays next**), `specs/NNN-*`, configuration-key, metric, S3-key or
  frontend change.
- decimal-precision-cap: No Parquet artifact carries a decimal column wider than `decimal(38, s)`,
  and a value that needs more is written NULL and counted (issue #382, the owner's option (a) of
  2026-10-06). A DBF writer stores a number its field cannot hold in exponent form (`.12E+17` in a
  field seven wide), nothing bounds the exponent, and the widening of PR #55 had no ceiling either:
  `.12E+40` in a `numeric(7,2)` typed the column `decimal(42,2)`, which BitBi, DuckDB and Spark —
  exact only to 38 digits — refuse with the whole file, i.e. the table's snapshot, delta file and
  completed-batch file all lost to one cell. **One rule for all three writers**:
  `ParquetSchemaMapper.MAX_DECIMAL_PRECISION = 38` and `cappedDecimalPrecision`, used by both
  widening implementations (`ParquetCheckpointWriter.widen` behind `DecimalEnvelope` /
  `widenDecimalsToFit` — the folded snapshot, the streamed bootstrap/merge passes and per-segment
  egress — and `DeltaParquetWriter.widenDecimals` — the streamed and grouped completed-batch
  writers), and the NULL is written by the one coercion seam they share
  (`ParquetCheckpointWriter.coerce`): a value whose precision at the column's scale exceeds the
  field's is NULL, which after widening can only be a value past 38, so the cell agrees across the
  artifacts. **The metric gains `reason=overflow`** on `delta.parquet.unrepresentable-decimals`
  (additive, registered at zero), not a reuse of `non_finite` or `malformed`: its remedy is a third
  one (the source data or the declared schema), and an alert on either existing reason would
  misdirect. `DecimalDegradeTally` gains the counter, `warnDegraded` one WARN per table for it, and
  `DeltaMetrics.unrepresentableDecimalsDegraded(tally)` replaces the per-reason pairs at the three
  reporting sites, so a fourth reason cannot be forgotten at one of them. **Decided while working,
  as the ticket asked**: the cap applies to the **declared** type too — `numeric(50,2)` is typed
  `decimal(38,2)` — since the reader refuses the file whatever made the column wide; a declared
  scale above 38 cannot be `decimal(38, s)` at all and is carried as **text**, the bare-`numeric`
  rule, rather than rounded (`rendersAsParquetDecimal` follows the mapper, so #233's SQL key guard
  agrees). The cap is `min(needed, 38)`, so a column holding one overflow is typed `decimal(38, s)`
  rather than as wide as its surviving values. Unchanged: the value stays in the segment and the
  frame, and `/sql-changes` carries it as text. **One consequence stated rather than fixed**: on a
  keyless table the snapshot's row now has NULL in that key cell while the SQL stream addresses it
  by the value — before the cap that table had no readable baseline at all; filed as #393.
  **Tests**, red first (`decimal(42,2)`): `ParquetCheckpointWriterTest` (capped at 38 with the cell
  NULL and `overflow` 1, exactly 38 digits kept, the streamed open table byte-identical with the
  overflow), `DeltaParquetWriterTest` (segment file, streamed batch file, grouped batch writer),
  `ParquetSchemaMapperTest` (declared `p > 38` capped, `s > 38` text, and per cell in
  `ParquetCheckpointWriterTest`), `DeltaMetricsTest` (three reasons at zero, one tally reports all),
  and — review round 1, since the writer tests cannot see a reporting site dropped — one service
  test per artifact: `DeltaEgressServiceTest` and `BatchParquetFinalizationServiceTest` on a real
  registry, `CheckpointServiceTest` (streamed and folded) on the tally handed to the metric.
  **Mutation-proven**: `cappedDecimalPrecision` returning `needed` reddens six tests; dropping the
  coercion's overflow branch reddens five (Avro then refuses "precision 42 as max precision 38");
  deleting the report call in `DeltaEgressService`, `CheckpointSnapshotMaterializer` or
  `BatchParquetFinalizationService` reddens that artifact's service test(s). No REST, gRPC, proto, DTO, migration (**V61 stays next**),
  `specs/NNN-*`, configuration-key, S3-key or frontend change; one metric tag value added. See
  `docs/delta-client-v2-guide.md` ("A value too wide for any decimal column"),
  `docs/parquet-export-plugin-guide.md`, `docs/bitbi-integration.md`.
- bitbi-reactivate-noop: A second `POST /api/v1/plugins/bit-bi/activate` on an already active
  plugin merges `pluginData` and changes nothing else (issue #383, found answering Bit BI's
  question 66(b) while they prepare a second account). `PluginActivationService.activate` already
  answered that call 200 with no key ("the existing key remains valid"), but it ran
  `plugin.onActivate` on every branch, and `BitBiPlugin.onActivate` issues a new key, moves
  `baseline_batch_id` to the account's latest completed batch and re-captures
  `plugin_delta_baselines` from the current checkpoints. So the key the caller held stopped
  working, the new one was shown to nobody, and the mirror's SQL baselines moved: an unrequested
  reinit, recoverable only by an owner rotation. **The hook now runs only for a new activation or
  a reactivation**, which is what `Plugin.onActivate`'s own Javadoc already said ("the newly
  created or reactivated activation record"). The service broke that contract; the SPI did not
  need a second hook. No separate `onUpdate` was added, because an update has nothing to do but
  the `pluginData` merge `AccountPlugin.updatePluginData` already does. `parquet-export` behaves
  the same as before (its `mintCredentials` already skipped an existing login). A reactivation
  still issues and returns a new key. **Found while working, fixed here because the ticket's
  reactivation criterion was false without it**: `JpaPluginDeltaBaselineRepository
  .deleteByAccountPluginIdAndSiteId` was `@Modifying(clearAutomatically = true)` without
  `flushAutomatically`. Hibernate's AUTO flush flushes only entities in the DELETE's own tables,
  and `account_plugins` is not one of them, so the capture in `onActivate` detached the unflushed
  activation. Every bit-bi activation of an account with sites lost the `baseline_batch_id` it had
  just set. Every reactivation left the row `is_active = false` while answering active, with a
  key `validateApiKey` never accepted. Reinit was spared only because `recaptureForSite` runs a
  flushing changelog-segment update first. The fix is `flushAutomatically = true`, the
  `JpaChangelogSegmentRepository` convention, with a comment saying why it is load-bearing.
  **Tests** on the real `BitBiPlugin`, not a mocked hook (`PluginActivationIntegrationTest
  .RepeatedActivation`): between two activations the account gains a newer completed batch and
  the site's checkpoint moves forward, and still the first key authenticates, the stored
  `baseline_batch_id` (raw column after a flush) and the delta baseline are unchanged, and the
  response carries no key. A new activation stores its baseline batch. A reactivation reaches
  the row as active, its new key authenticates and the old one does not.
  `PluginActivationServiceTest` now verifies that an update never calls `onActivate`.
  **Mutation-proven**: the hook back on the update path with the key still suppressed (the
  pre-#383 shape) reddens the repeated-activation case, on the key first and on the baseline batch
  once the key check is relaxed. Dropping `flushAutomatically` reddens all three cases. No REST
  route, gRPC, proto, DTO shape, migration (**V61 stays next**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change. See `docs/bitbi-integration.md`
  ("Calling `activate` again on an active plugin").
- dev-row-group-8mib: Dev writes Parquet row groups of 8 MiB instead of the 16 MiB default, so Bit BI's
  reader takes every table (issue #385). Bit BI decodes a row group whole and refuses one above six
  million cells (their question 67); a writer closes a group by buffered bytes
  (`delta.parquet.row-group-bytes`), and in `fyt-new`'s checkpoint of 2026-10-06 the widest table,
  `nsfwork`, came to 177 355 rows a group, about 6.2 million cells, with 23 more of the 87 tables
  above 25 000 rows a group. The byte limit stays a byte limit, as the CR decided; the key is lowered
  where the consumer is. `k8s/overlays/dev/configmap-patch.yaml` sets
  `DELTA_PARQUET_ROW_GROUP_BYTES: "8388608"`; `application.yml`'s default and the stage and prod
  overlays are untouched. Only the split changes — the rows are the same, a writer holds half the
  buffer, the footer carries about twice the row groups, compression is a little worse. Checkpoint
  snapshots take it on the next nightly build; batch and delta files already written keep their
  groups. **Guard**: `ParquetRowGroupDeploymentTest` (fast gate, over every file under `k8s/`, with
  `S3OrphanSweepDeploymentTest`'s manifest reader): the dev overlay sets exactly 8 MiB in one
  spelling, the key is the placeholder `application.yml` binds, the value sits below the default,
  and no other manifest sets the key in either the placeholder or the relaxed-binding spelling. The
  pre-commit hook's `k8s/*` branch runs it. `ParquetScratchCeilingBudgetTest` does not read this key
  and is unchanged. Mutation: the key added to the stage overlay reddens the "no other manifest" case;
  the guard was red on the dev case before the value was set. All three overlays render with
  `kubectl kustomize`. **Not in the PR**: the deploy (`deploy-dev/*` tag, a human step), the check
  that `nsfwork`'s largest group roughly halves after the first night, and telling Bit BI the date.
  No production code, REST, gRPC, proto, DTO, migration (**V61 stays next**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change; one configuration value, in one overlay. See
  `docs/delta-client-v2-guide.md` ("Row-group budget") and `docs/bitbi-integration.md` ("Download
  Baseline Files").
- batch-parquet-lost-enqueue: A completed batch whose `AFTER_COMMIT` Parquet enqueue was lost still
  gets its work rows, and still before its site's later batches (issue #380, the hole #378 named).
  `BatchParquetFinalizationListener` creates the rows after the completion commit (#099), so a pod
  dying in that window, or an enqueue that throws, left a completed batch with published segments
  and no row: #378's head-of-queue rule saw nothing to wait for, later batches were built past it,
  the Parquet Export catalog (which does not enqueue on list) never showed it, and only an owner
  download backfilled it, after its successors. **Both of the ticket's second and third candidates,
  sharing one predicate** (`AWAITING_ENQUEUE` in `JpaBatchParquetArtifactRepository`): `COMPLETED`
  or `COMPLETED_WITH_WARNINGS` (the two statuses that publish `BatchCompletedEvent`), a
  non-provisional segment, no artifact row, `started_at` within new
  `delta.batch-parquet.enqueue-horizon-hours` (168, refused below 1 by name). `findNextRetryable`
  holds a site back while an earlier batch satisfies it, and `BatchParquetFinalizationWorker.sweep`
  now runs `recoverLostEnqueues` on the worker's own pool before draining (still `HANDOFF` in the
  inventory): every such batch completed more than two minutes ago (the grace leaves it to its own
  listener) goes through the same `enqueueBatch`, one transaction per batch; one that actually got
  rows is a WARN and new `delta.batch-parquet.enqueue.recovered` (registered at zero), a failing one
  an ERROR that costs that batch alone. The listener's ERROR now points at the sweep, not at the
  lazy download. **The shared horizon is the design**: a gate wider than the sweep would wait for a
  batch nobody enqueues, a sweep wider than the gate would publish a recovered batch after its
  successors; bounded, the gate waits at most the horizon if a recovery keeps failing, and pre-036
  history (rowless by design) is not swept in wholesale, which 036's lazy backfill avoided.
  **Rejected**: enqueueing inside the completion transaction — #099's reason stands (an enqueue
  failure would roll back `SessionEnd` and the client retries the whole session), plus a
  `CONTINUOUS` session's per-segment stats read would sit under the commit's locks. **Left out of
  order, documented**: a batch older than the horizon, a batch ending `NOT_COMPLETED`/`FAILED`/
  `CANCELLED` (never enqueued after commit), an admin requeue (039). No migration (**V61 stays
  next**): the sweep reads `idx_batches_started_at`, the gate `idx_batches_site_started_id`.
  **Tests**: `BatchParquetArtifactRepositoryIntegrationTest` (an owed earlier batch holds the next
  one, then #378 takes over once it has rows; an empty session, a `NOT_COMPLETED` batch, a batch
  before the horizon and a provisional-only one do not; `COMPLETED_WITH_WARNINGS` does; the sweep
  query's order and grace; gate and sweep select the same batches),
  `BatchParquetFinalizationIntegrationTest` (a FULL_SNAPSHOT whose enqueue was lost: the DELTA stays
  `PENDING`, the catalog is empty, the sweep recovers the snapshot, the catalog lists it first),
  `BatchParquetFinalizationServiceTest` (horizon passed to the claim, only created rows counted,
  per-batch failure isolation, counter at zero, refusal by name), `BatchParquetFinalizationWorkerTest`
  (recover before drain on the tick, not on a wake, a failed listing still drains).
  **Mutation-proven**: dropping the gate reddens four tests including the end-to-end one; dropping
  `provisional = false` reddens the sweep-query case; counting a raced batch reddens the counter
  case; a sweep that skips recovery reddens both worker cases. One configuration key and one metric
  added; no REST, gRPC, proto, DTO, migration, `specs/NNN-*`, S3-key or frontend change. See
  `docs/cr-unified-batch-parquet.md` ("Durability and retries") and
  `docs/parquet-export-plugin-guide.md` ("Order, epochs and what to skip").
- batch-parquet-site-order: A site's completed-batch Parquet files are built, published and listed
  in batch order, so a DELTA can no longer be listed before the FULL_SNAPSHOT it follows (issue
  #378, seen 30.09 on a site whose large snapshot was still building when the next small delta was
  built). `JpaBatchParquetArtifactRepository.findNextRetryable` barred only a second worker on the
  **same** batch; nothing held a site's later batch behind an earlier one, so with
  `delta.batch-parquet.max-concurrent=2` the delta was built and published first. The Parquet Export
  catalog orders batch files by `ready_at`, and the guide's `lastSeq <= applied_seq -> skip` then
  made the consumer skip the snapshot for good. A snapshot in `FAILED` backoff (up to ~1 h) opened
  the same hole. **Option A of the ticket**: the queue's head is per site, the shape egress and
  delta-SQL have had since #243. A row is claimable only while no table of an **earlier** batch of
  its site is `PENDING`/`BUILDING`/`FAILED`; earlier means `(batches.started_at, batches.id)`, since
  a site has one active batch at a time. The `batches` joins sit inside the `NOT EXISTS`, so the
  outer statement stays on one table and `FOR UPDATE SKIP LOCKED` locks no `batches` row. The
  earliest unfinished batch of a site is never held back, so the rule cannot deadlock. Every table
  of batch N is terminal before batch N+1 is claimed, and `ready_at`/`updated_at` come from one
  monotonic watermark, so the catalog's order within a site **is** batch order: the catalog, its
  cursor and `since` are unchanged. **Rejected**, as recorded on the ticket: B, a separate
  publication boundary (a migration and new publish logic for no gain, since a delta cannot be
  applied before its snapshot anyway), and D, ordering the catalog by seq (an artifact that became
  `READY` later would land behind the client's cursor and never appear). **Decided while working,
  as the ticket asked**: `ABANDONED` stays terminal and lets later batches through, because blocking
  behind it would stop the site for ever. A re-baseline makes this the common case: its commit
  discards the old segments, so an old artifact still queued ends `ABANDONED` (#244), and it now
  reaches the catalog **before** the snapshot. The tables of one batch are still published one
  transaction each: a sweep can see part of a batch, but never a later batch before the rest of it.
  An admin requeue (039) or an owner-download lazy backfill still returns an old batch after its
  successors; the requeued batch becomes its site's head again. **Contract, additive**:
  `ParquetFileResponseDto.sessionMode` (after `status`), `LOWER(batches.session_mode)` from V47:
  `full_snapshot`/`delta`/`continuous`; null for delta and checkpoint files and for a batch with no
  mode. **Guide**: the consumer's watermark is a pair (epoch, seq). The first file of a new
  `batchId` with `sessionMode = full_snapshot` clears all the site's tables and is never skipped by
  `lastSeq`. `abandoned` means "chain broken, wait for the next `full_snapshot` or reload from
  `type=checkpoint`", not "stop for ever". The guide shows re-baseline, wipe (seq restarts at 1) and
  a client resending a snapshot from seq 1. An explicit epoch field in the listing (needs V61) and
  refusing a seq rollback without a new `generation` were not taken, per the ticket. **Tests**:
  `BatchParquetArtifactRepositoryIntegrationTest` covers the real SQL. An earlier batch
  `BUILDING` with a live lease, or `FAILED` in backoff, holds the next batch back; one unfinished
  table holds the whole next batch; `READY`/`ABANDONED` release it; another site is built meanwhile;
  a later unfinished batch does not hold an earlier one back; a `started_at` tie is broken by id.
  `BatchParquetFinalizationIntegrationTest` covers the whole worker: two batches queued in the
  inconvenient order are published and listed through `ParquetExportCatalogDao.findBatchFiles`
  snapshot first; a real `DeltaRebaselineService.reset` lists the old batch `abandoned` ahead of the
  `full_snapshot`; after a real wipe the new seq-1 snapshot is listed alone as `full_snapshot`.
  `ParquetExportFilesContractTest` pins the batch body whole through `WireJson`, and
  `ParquetExportIntegrationTest` covers `sessionMode` from the table, null without it and on
  delta/checkpoint files. **Mutation-proven**: removing the head-of-queue condition reddens eight
  tests (six repository cases, the order case and the re-baseline case); dropping `FAILED` from the
  unfinished set reddens the backoff case. No REST route, gRPC, proto, migration (**V61 stays
  next**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change; one additive DTO
  field. See `docs/parquet-export-plugin-guide.md` ("Order, epochs and what to skip") and
  `docs/cr-unified-batch-parquet.md` ("Durability and retries").
- site-delete-delta-history: Deleting a site with Delta v2 history works, and takes its objects with
  it (issue #367, found working #366). `SiteService.deleteSite` predated Delta v2: it deleted
  uploaded files, error logs and batches one by one and knew nothing of changelog segments, so every
  site with a committed segment was refused — `changelog_segments.batch_id` (V30) has no
  `ON DELETE` action, and `account_plugins.baseline_batch_id` (V25) is `ON DELETE RESTRICT` — and
  the site's `delta/{siteId}/segments/`, `checkpoints/{siteId}/` and `egress/{siteId}/` objects were
  never deleted, which the orphan sweep then leaves alone for ever (a prefix with no `sites` row is
  held back unless `reclaim-unknown-sites`). The integration test reproduced it before the fix, on
  the baseline FK first. **The wipe was reused in part, not whole**: its transactional core (steps
  3–10 — collect keys, plugin SQL, delta baselines, segments, checkpoints, batch Parquet, error
  logs, detach baseline batches, bulk-delete batches) moved unchanged into
  `delta/application/DeltaSiteHistoryPurge.purgeRows`, `@Transactional(MANDATORY)`, which both the
  wipe and the delete call, so the two lists cannot drift apart again; the wipe's lock,
  live-session guard, epoch reset and `SITE_HISTORY_WIPE` audit describe keeping a site and stay in
  the wipe. **`SiteService` reaches it through a port, `site/domain/SiteHistoryPurge`** (review
  round 1): `delta.application` already depends on `site.application`, so naming the delta class
  from `site` would close a package cycle. **Two phases, not one transaction** (also round 1): the
  first cut deleted objects in an `afterCommit` callback, where the connection is still bound, so
  the prefix walk — as long as the site's history — held it on the request thread, the
  #147/#164/#234 hold. `deleteSite` is now `@Transactional(NEVER)`: a `TransactionTemplate` deletes
  the history, device authorizations, the schema and the site row (sync state and refresh tokens
  by cascade), and only after it returns does `deleteObjectsOfDeletedSite` — which refuses an
  active transaction — delete the exact keys the rows named, then the three prefixes a page at a
  time, with no time cut-off (the site row is gone, so nothing can name those objects) and nothing
  thrown: what it cannot reach is logged as left behind. The walk stays **synchronous on the
  request thread, deliberately**: a page of heap, about `2 x N / 1000` S3 calls for N objects
  (some 64 for a year of an 87-table site's superseded checkpoints), no connection held, on a rare
  operator action whose caller waits anyway — a background executor would add a pool to the
  connection-demand audit for no saving. That also fixes an older inversion: uploaded files' objects were deleted inside the
  transaction, before the commit, so a rolled-back delete left rows pointing at deleted files. The
  delete does not refuse a live session (the session's next commit fails on the missing batch or
  site). `ON DELETE CASCADE` on `changelog_segments.batch_id` was weighed and not taken — every batch
  delete would silently take segments with pending queue work, which #212 made explicit — so **no
  migration (V61 stays next)**. `SiteService` swaps four constructor dependencies for the port and
  a `TransactionTemplate`; `DeltaSiteWipeService` loses eight. **Tests**: `SiteDeletionIntegrationTest` (a site with a
  committed segment, checkpoint + frame, sync state, READY batch Parquet, error log, uploaded file
  and an activation whose baseline is the site's batch is deleted with all its rows, the activation
  kept and detached, and all three prefixes empty — including a delta Parquet and a stray segment
  object no row names; a delete whose transaction fails — a trigger scoped to the test's site refuses
  the site row — leaves every row and object in place; a delete inside a caller's transaction is
  refused and deletes nothing), `SiteServiceTest` (the rows inside the transaction and the objects
  after it with none active, in that order; a failed purge deletes nothing else; `NEVER` pinned —
  the pre-Delta mock sequence is gone with the behaviour it described), `DeltaSiteHistoryPurgeTest`
  (the object phase refuses a transaction and touches no object), and the unchanged
  `DeltaSiteWipeServiceTest`/`SiteHistoryWipeIntegrationTest` over the real purge. Mutation-proven:
  deleting objects inside the transaction reddens the order unit test and the wired delete case (the
  guard fires); dropping `NEVER` reddens the pinned annotation and every wired case; dropping the
  guard reddens its unit test; dropping the prefix walks reddens the delete case on the stray
  segment. No REST, gRPC, proto, DTO, migration,
  configuration-key, metric, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("Site
  history wipe and the generation epoch", "Objects no row references are reclaimed").
- snapshot-prefix-bootstrap: A site's first checkpoint streams its `FULL_SNAPSHOT` even when a DELTA
  or CONTINUOUS tail already sits behind it, in two ticks (issue #374). #292's streamed bootstrap was
  chosen only when the **whole** history was `FULL_SNAPSHOT`, and #293's merge needs a frame, so a
  snapshot with one DELTA behind it and no frame was folded whole — and the client sends a DELTA every
  day while the build runs at 02:00, so for a real site #292 practically never applied. Seen on dev:
  `fyt-new` (`c6e351ce…`) after the 28.09 wipe, a daytime FULL_SNAPSHOT (seq 1 → 5 020 646) plus the
  day's DELTA, and the first build refused with `fold_too_large` at 1 207 959 669 bytes against a
  1 207 959 552-byte budget — every night after as the history grows, pointer 0, retention frozen,
  "Checkpoint failed" in the UI. **The owner's variant 2, "two ticks"**, over one build that would
  merge the local prefix frame against the tail at once (two frames on scratch, a change to the
  #193/#296 reserve): the first build streams the prefix alone exactly as #292 does and parks the
  pointer at the **snapshot's** last seq; the tail stays as segments and the next build, which now has
  a frame, merges it (#293, hash partitioning included). The accepted price is one night of checkpoint
  lag on the tail, visible in `delta.seq.lag` and in retention. **The split** (`snapshotPrefix`): the
  leading run of segments of **one** `FULL_SNAPSHOT` batch, contiguous among themselves and first in
  the loaded history; a non-empty tail with no `FULL_SNAPSHOT` segment of any batch, each starting
  strictly after the prefix's last seq. Anything else — no snapshot at the head, a gap inside the
  prefix, two snapshot batches, a snapshot interrupted by its tail and resumed, a tail segment inside
  the prefix — takes the pre-#374 path unchanged, and a history that is all `FULL_SNAPSHOT` still takes
  #292's branch as before. **One reading of the ticket was taken rather than inherited**: it asked for
  a prefix "contiguous from seq 1", and that is read as "first in the history", because
  `SiteSyncState.resetForRebaseline` keeps `lastAppliedSeq`, so a re-baseline's snapshot starts
  wherever the old history ended and a literal seq-1 rule would have left re-baselined sites in the
  same trap; at pointer 0 without a frame the build loads the whole committed set, so the first
  segment is the start either way (#292 never required seq 1 either). A prefix that breaks the
  INSERT-only contract falls back to folding the **whole** history, tail included, in one build.
  `delta.checkpoint.streaming-bootstrap=false` turns it off with the rest of #292. The scratch reserve
  is unchanged — the prefix build is #292's shape exactly. **Tests**, red first on
  `FoldTooLargeException`: `CheckpointServiceTest` (DELTA and CONTINUOUS tails at a 64 KiB budget —
  tick 1 streams the prefix with no fold sample and the frame equal to the prefix's fold, tick 2
  merges to the fold of the whole history by `ChangelogMergeEquivalenceTest`'s rule; the published
  row count; six unsplittable histories each still refused by the general fold; the contract
  fallback; the flag; a tail over budget partitioned on tick 2) and
  `CheckpointSnapshotPrefixIntegrationTest` on LocalStack (both tail modes: pointer at the snapshot's
  end after tick 1, then frame and every `snapshot.parquet` equal to the fold of the whole history).
  **Mutation-proven**, six ways, each reddening its own case: the prefix branch removed (four unit
  cases, both integration cases), the overlap check, the no-snapshot-in-tail check (two cases), the
  one-batch check, the contiguity check, and the snapshot-at-the-head check. The DoD's night on dev
  (`c6e351ce…` building its 87 checkpoints) needs a `deploy-dev/*` tag, a human step. No REST, gRPC,
  proto, DTO, migration (**V61 stays next**), `specs/NNN-*`, configuration-key, metric, S3-key or
  frontend change. See `docs/delta-client-v2-guide.md` ("A snapshot with a tail behind it is built in
  two ticks").
- row-hash-docs: The `row_hash` documentation says the three things the client's change request says
  and #369's text did not (issue #373, documentation only). The client's CR —
  `dbf-data-extractor/documents/cr-row-hash-server.ru.md`, updated after #369 was implemented — was
  checked against `develop` and the server already behaves as it asks; what was missing were the
  clarifications a data consumer needs. **A row inserted before the field existed** has no hash on
  the server, yet its `DELETE` may carry one (CR §2, §3.3), so a `DELETE` is matched by `key` and the
  hash on it is extra information, not a matching condition — the proto comment on
  `ChangeRecord.row_hash` gains that clause (comment lines only: a comment is not in the descriptor,
  so the client's `DeltaWireContractTests` and every field number and type are untouched), and the
  guide says it beside the rule it qualifies. **`(table, row_hash)` is not unique** under the
  client's off-normal `[ingestion.keyless] track_duplicates = true` (CR §3.2), where the hash names a
  row's content and N copies go out as N `INSERT`s with one hash; the server never relied on
  uniqueness (identity stays the full `key`), but the guide called the pair the row's identity
  without a caveat and the consumer guides said nothing, so a Bit BI or Parquet Export user could
  take `_row_hash` for a unique key and collapse copies that still exist. The Parquet Export and Bit
  BI guides now say it is not a unique key, must not be deduplicated or collapsed on, and is null for
  rows written before the client sends it; `docs/cr-delta-client-v2.md` (+ `.ru.md`) adds the caveat
  to OQ-1, whose "full-row key is treated as unique" that mode contradicts. **`_row_hash` stays the
  last column** of every Parquet artifact — the owner's decision of 2026-09-29, now stated as one,
  against CR §4.5's sketch of placing it beside `_op`/`_seq`/`_changed`; the CR is to be corrected on
  the client side. The CR is linked from the guide, `docs/cr-delta-client-v2.md` and
  `specs/043-row-hash/spec.md`. No code, test, REST, gRPC field, DTO, migration (**V61 stays next**),
  `specs/NNN-*` number, configuration-key, metric, S3-key or frontend change. See
  `docs/delta-client-v2-guide.md` ("`row_hash`").
- changerecord-row-hash: The client's row identity travels from the wire to every artifact a row is
  written into (issue #369, the server half of dbf-data-extractor #157). `ChangeRecord` gains
  **`bytes row_hash = 7`** — field 7 was free on both sides — the 32-byte SHA-256 of the client's
  canonical row form, which it already computes as the key of its keyless diff. **Opaque**: never
  recomputed or verified. **Additive**: `key` keeps the full row and stays authoritative, so the fold
  identity, the delta `DELETE` rows and the Bit BI SQL `WHERE` are unchanged. One reader decides what
  counts as a hash, new `RowHash`: exactly 32 bytes is present, empty is an older client (and every
  existing segment and frame), anything else is **dropped at ingestion** before the record is staged,
  with one WARN per session and the session committing — there is no `ErrorCode` for it and the
  shipped client never sends one. It is **not** part of `content_hash` (`ChangelogContentHash` names
  its fields explicitly), so a client that already sends one gets the same hash. **Where it goes**:
  the segment byte for byte; the fold (`FoldedRow.rowHash` — set by the creating record, kept by an
  `UPDATE`, which never re-identifies a row, gone with the `DELETE`; a seeded `UPDATE` takes its own,
  empty from the shipped client), charged **72 bytes** in `estimatedRetainedBytes` (`ByteString` 24,
  array header 16, payload 32) while the fifth reference fits the 32-byte object the four-reference
  row already padded to, so `ROW_BYTES` stays 112 and `max-fold-bytes` is not under-counted (#290);
  every frame producer — `CheckpointFrame` (fold), `CheckpointFrameWriter` (streamed bootstrap #292
  and merge #293) and `ChangelogMerge` (a patched row keeps the **frame row's** hash, as the fold keeps
  it on an `UPDATE`; a replaced, re-created or new row carries the delta row's), since a frame is the
  next build's seed and a hash dropped there is gone for good, the way `source_ts` is; and a trailing
  nullable **`_row_hash`** column, **64 lowercase hex characters** (owner's decision — the client's
  own form, BI-friendly, twice the bytes of `fixed(32)`), in the delta file, the completed-batch file
  and — also the owner's call — the checkpoint `snapshot.parquet` that Bit BI's `/files` and Parquet
  Export's `type=checkpoint` serve, from both snapshot paths (folded rows and a frame re-read).
  **One call taken here**: the column is **appended** after the declared columns rather than placed
  beside `_op`/`_seq`/`_changed` as the ticket sketched, so no column a positional reader knew moves;
  a by-name reader must tolerate one extra `_`-prefixed column, and a declared column named
  `_row_hash` would collide with it as one named `_op` already would. **Not done, deliberately**:
  folding keyless tables by the hash (a client defect would merge rows silently, and a mixed history
  needs a fallback identity — #290's reasoning) and addressing Bit BI SQL by it (DDL in the mirror).
  **Tests**: `RowHashTest`; `DeltaIngestionRowHashContractTest` (older client unchanged, 32 bytes
  staged as sent, 31/64/1 bytes dropped with exactly one WARN while the session commits against a
  `content_hash` computed without the field); `RowHashPropagationTest` (codec, content hash, fold
  rules, all frame producers including a partitioned merge and a re-created row, a pre-#369 frame
  re-folding, the three Parquet artifacts and egress through the codec); `ChangelogMergeEquivalenceTest`
  now compares the hash too and requires the fixture to yield rows with and without one, since
  equality alone cannot tell "both carry it" from "both dropped it"; `ChangelogFoldFootprintTest`
  (+72 bytes, a same-width `UPDATE` weighs nothing, the `DELETE` refunds it); `ParquetSchemaMapperTest`;
  `DeltaSqlGenerationRowHashTest` (the SQL is byte-identical with and without the field); and
  `CheckpointRowHashIntegrationTest` on LocalStack for the streamed bootstrap, the merge and a folded
  first build, frame and snapshot both. **Mutation-proven**, 14 ways, each reddening its tests: the
  hash dropped from `CheckpointFrame` (8), `CheckpointFrameWriter` (1), the merge's patched row (6),
  the fold's `UPDATE` (8), the footprint (1), each of the two delta renderers (2 + 2), the snapshot
  renderer (2), the ingestion drop and its once-per-session flag (1 + 1), the field fed into the
  content hash (3), `RowHash.of` accepting any length (3), and each of the materializer's two snapshot
  paths (1 + 1, integration). No REST, DTO, migration (**V61 stays next**), configuration-key, metric,
  S3-key or frontend change; one proto field, and the Parquet schema of all three artifacts gains a
  column. See `docs/delta-client-v2-guide.md` ("`row_hash`"), `docs/cr-delta-client-v2.md` (§6, OQ-1),
  `specs/043-row-hash/`.
- sql-null-where: A Bit BI DELETE or UPDATE whose key holds a NULL reaches its row (issue #370).
  `SqlStatementGenerator` built every WHERE condition as `col = <literal>`, and a NULL value
  rendered the literal `NULL` — `col = NULL`, which SQL never evaluates as true, so the statement
  applied without an error and changed no row. A keyless table sends the whole row as its key, so
  one NULL column was enough (on DBF an empty or zero date arrives as NULL), and the mirror kept
  rows its source had deleted, or collected a duplicate when a row was deleted and re-inserted with
  a changed value. **The fix is one helper for all four WHERE clauses** (DBF UPDATE/DELETE, CDC /
  Delta v2 UPDATE/DELETE): `col IS NULL` where the rendered value is SQL NULL, `col = <literal>`
  everywhere else. **`IS NULL` only where the value is NULL, not `IS NOT DISTINCT FROM` on every
  column** — the ticket's own preference: one rule for both cases, but PostgreSQL does not index
  it, and every non-NULL comparison would pay for the rare NULL one. The helper keys on the
  *rendered* literal rather than the raw value, because an empty DBF Integer/Currency cell renders
  `0` and its INSERT wrote the same `0`, so `= 0` is what addresses the row; no formatter branch
  returns a bare `NULL` for anything else (a string spelling `NULL` comes back quoted, pinned).
  `SET col = NULL` and `VALUES (…, NULL)` are assignments and unchanged. A nullable column in a
  unique key takes the same rule, since the key is whatever the client sends. **One neighbouring
  reason had to be rewritten, not the code**: `DeltaSqlGenerationStrategy` skips a record whose key
  holds a decimal it cannot represent (#215), justified by "the degraded NULL renders `col = NULL`
  and matches nothing"; after this fix it would render `col IS NULL` and reach every row whose key
  really is NULL, so the skip stays and its comment, the WARN (`… cannot address its own row`) and
  the guide say why. **Tests**, red first: `SqlStatementGeneratorTest.NullInWhereClause` (CDC
  DELETE and UPDATE, DBF DELETE and UPDATE with empty Date/Character cells and an Integer staying
  `= 0`, `SET = NULL` kept, a quoted `'NULL'` string still compared with `=`),
  `DeltaSqlGenerationStrategyTest` (a keyless DELETE and a nullable unique key, through the
  strategy — the #263 lesson), `DbfSqlGenerationStrategyTest.NullInWhereClause` (a deleted row
  through the diff, types from the `TableSchema`), and `BitBiSqlNullPredicateIntegrationTest`,
  which applies the generated INSERT → UPDATE → DELETE to session-private `TEMP` tables in the test
  PostgreSQL and asserts the row is changed and removed while a row whose column is set survives
  (semantics, not text). Mutation: `wherePredicate` put back to `col = <literal>` reddens seven unit
  tests and all three integration cases. **Files already delivered are not rewritten** —
  `/sql-changes` returns the stored objects, so a diverged mirror is repaired by `reinit`. One
  stale sentence is left on purpose: `ValueMapper.isUnrepresentable`'s Javadoc still says the
  degraded key "produces a `WHERE col = NULL`"; it is a delta class and the parallel #369 edits that
  package. No REST, gRPC, proto, DTO, migration (**V61 stays next**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change. See `docs/bitbi-integration.md` ("NULL in a
  WHERE Clause").
- batch-table-stats-serializable: A batch with stored Delta totals can be deleted again (issue #366,
  a regression of #346). `BatchTableStats` — the value type of the `batches.table_stats` JSONB map
  V58 added — was not `Serializable`, and hypersistence-utils 3.15 clones a JSON attribute that is
  neither a `String` nor a `JsonNode` by Java serialization. Hibernate clones it on **`em.remove`**,
  whose deleted state is a deep copy, so every `batchRepository.deleteById` of a batch holding at
  least one table's totals failed with `NonSerializableObjectException` while loading, changing and
  flushing the same batch worked — which is why the seal-by-seal writer of #346 was green and the
  nightly retention on dev was not (`errors=1` on 29.09, the batch kept, and with it its segments,
  SQL generations and batch Parquet: #344's class of accumulation). Three paths were broken: batch
  retention (`BatchRetentionTransaction`), the admin batch delete (`BatchDeletionService`, a 500) and
  site deletion (`SiteService.deleteSite`, rolled back). JPQL bulk deletes were not (the site history
  wipe's `deleteBySiteId` passed). Almost every batch is affected: each post-V58 Delta batch records
  totals, and V58/V60 backfilled them onto finished ones; an empty map serializes fine. **The fix is
  `implements Serializable`**, the #302 fix for `TableChangeStats` verbatim; the record and the JSON
  shape are unchanged (Jackson writes it by its components), so no migration (**V61 stays next**).
  **Tests**, red first with the production error: `BatchRetentionIntegrationTest` deletes an expired
  batch with totals through `runCleanup` as the scheduler does, and new
  `BatchWithDeltaTotalsDeletionIntegrationTest` covers `BatchDeletionService.deleteBatch` and
  `SiteService.deleteSite`; the totals are seeded by SQL in V58's shape, which is what the backfill
  left on production rows. The existing fixtures never filled `table_stats`, and #346's tests never
  deleted a batch — the gap between them was the bug. **Guard**:
  `JsonbAttributeSerializableConventionTest` (fast gate) scans every `@Entity`/`@Embeddable`/
  `@MappedSuperclass` under `com.bitbi.dfm`, takes each attribute whose `@Type` is a hypersistence
  JSON type and walks its generic type: a `Map`/`Collection`/array is a container and its arguments
  are walked; any other class must be concrete and `Serializable`, and a class of this application is
  walked field by field, since serialization needs the whole graph. `Object` is accepted (untyped
  JSON binds to serializable JDK types; code putting a non-serializable object into such a map by hand
  is the stated gap), a type variable or wildcard is refused. It fails closed — the scan must find
  `Batch.tableStats`, `ChangelogSegment.stats` and `SiteSchema.schemaData` — and its walker has cases
  of its own over synthetic types. Mutation: without `Serializable` on `BatchTableStats` the guard
  names `Batch.tableStats` and the three integration tests fail with the production message. The DoD's
  last item — the next nightly retention on dev reporting `errors=0` and batch `2713ce91…` gone —
  needs a `deploy-dev/*` tag, a human step. No REST, gRPC, proto, DTO, migration, `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change.
- batch-totals-from-artifacts: A snapshot batch whose segments were pruned before V58 gets its totals
  back from its completed-batch Parquet artifacts (issue #349). V58 (#346) backfilled a finished
  batch from the segments still present, so a batch retention had already thinned kept what remained —
  on dev `fyt-new`'s 17.09 FULL_SNAPSHOT would have read 363 259 records in 13 tables instead of
  5 012 611 in 87 — and a batch with no segment left stayed untracked and showed nothing. The records
  were never lost, only their count: `batch_parquet_artifacts` keeps one row per table with the exact
  `row_count` and (V51) seq range, and retention does not touch it. **V60** rebuilds the totals from
  there. **Three decisions, taken by the owner on the ticket** with the rejected options: `DELTA` and
  `CONTINUOUS` are **not** touched — an artifact's `row_count` counts every operation, SQL cannot
  split it into inserts/updates/deletes, and `table_stats` has no slot for "unknown", so the options
  were a lie on screen, a Batch Detail listing fewer tables than its own count, a DTO/Zod contract
  change for a one-off backfill, or a Java migration reading Parquet from S3 that ties startup to the
  bucket; on dev their segments are still intact and oldest-first pruning reaches them only after the
  snapshot's last ones, so V58 captures them whole if the V58 deploy lands first. A table whose
  artifact never became `READY` (`ABANDONED`, or still queued) is **merged**: it keeps what its
  remaining segments recorded and is absent with none, while `READY` tables take `row_count` as
  inserts. A batch with no `session_mode` (started before V47) is **skipped**, not proven a snapshot.
  Two guards make the rewrite safe to run over every batch: it never lowers what V58 stored (records
  and tables), and it writes only when the result differs, so a batch whose segments were never
  pruned is not written at all. `IN_PROGRESS` batches are left to their segment read, as V58 left
  them. **Tests**: `BatchTotalsFromArtifactsMigrationIntegrationTest` migrates a database of its own in
  the shared PostgreSQL server — V60 is a statement over every batch, and run against the shared test
  database it would rewrite and lock other classes' rows — replaying the history production lived:
  rows written at V57, segments pruned by deleting their rows, V58's real backfill, then V60. Eight
  scenarios (partly and fully pruned snapshot, intact snapshot, DELTA, no mode, merge with
  `ABANDONED`, running snapshot, artifacts below the segments); "untouched" is asserted on the row's
  `xmin`, since equal values cannot tell a rewrite from none. Mutation-proven one guard at a time:
  dropping the mode filter reddens the DELTA and no-mode cases, a READY-only merge the `ABANDONED`
  case, dropping `IS DISTINCT FROM` the intact case, dropping the never-lower guard its case, dropping
  the status filter the running case — each alone. No application code, REST, gRPC, proto, DTO,
  configuration-key, metric, S3-key or frontend change; **V60 is taken, V61 is next**. See
  `docs/delta-client-v2-guide.md` ("A batch's history outlives its segments").
- wave-board-script-coverage: The three branches of the process scripts no test reached are pinned
  (issue #360, MINORs from the correctness review of PR #359). **`wave.sh health`** runs on a process
  fixture through its two substitution points (`DFM_HEALTH_PS`, `DFM_HEALTH_CWD`) and a temporary
  `DFM_MAIN_ROOT`: a wait loop and a CI watch at the threshold or past it (`etime` in all three `ps`
  shapes, days included) and a server in a deleted worktree or in one whose issue is closed are
  reported; a younger loop, another project's loop, a server in an open worktree or in the main copy,
  a Gradle or Kotlin daemon and docker are not; `task_active` keeps a row alive by a fresh worktree
  file or a fresh transcript and reports the rest `STALLED`. **`--kill` is tested on real throwaway
  `sleep` processes** whose PIDs the fixture names under each kind's command line, because it is the
  one branch that acts on the machine and a PID taken on trust proves nothing either way: the three
  killable kinds die, the main copy's servers, an open worktree's server, both daemons and docker
  survive, and a leftover worktree and a stalled row are still reported rather than printed as killed
  (the report fixture's own PIDs sit above every `pid_max`, so a misfired kill hits nothing). **The
  `specs` and `proto` overlap keys** now have their positive path: two tickets taking a `specs/NNN-*`
  number, two declaring `delta-ingestion.proto`, and one naming the file, never share a wave; the three
  flags written on one line raise only the one that says yes — the `[^:\n]*` of `yes()` against a
  lazy `.*?` that would reach the neighbour's «да». **`board.sh sweep --fix`** on a `COLUMN` whose label
  is `status: ready to merge` moves the card to `In Review` and keeps the label. Mutation-proven, 17
  mutations each reddening its test (among them: the `Ready To Merge` target dropped, the specs key
  and either proto branch removed, `yes()` made lazy, days ignored in `etime`, `>=` made `>`, the
  daemon/docker skip removed, the main-copy guard removed, `kill_tree` not called, `--kill` applied to
  findings with no process). Tests only: no production code, script, REST, gRPC, proto, DTO, migration
  (**V59 is taken, V60 stays next**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend
  change.
- conflict-marker-guard: A line a merge conflict left behind fails the build (issue #342) — a diff3
  `|||||||` line had reached `develop` twice inside the two journals, invisible to every gate.
  `ConflictMarkerLineTest` reads every file `git ls-files` lists (binary skipped as git does) and
  fails naming `file:line` for a column-0 `<<<<<<<`, `|||||||` or `>>>>>>>` followed by a space or the
  end of the line, or a line that is exactly `=======` — no tracked file uses a seven-character
  setext underline, so that one is caught alone; lengthen the underline if a heading ever trips it.
  The same `git ls-files` list is a lazy input of `test`, so a docs-only commit no longer leaves the
  task UP-TO-DATE, and the pre-commit hook now runs `com.bitbi.dfm.documentation.*` for any path
  outside the backend, frontend and manifest branches. Mutation: `||||||| abc` in the journal reddens
  it. No production code, migration (**V60 stays next**) or contract change.
- hpa-nightly-scaling: The backend's HPA no longer scales on the nightly checkpoint sweep, and the
  backend deliberately carries no PriorityClass (issue #350). **Measured on dev** (Autopilot, Cloud
  Logging and Monitoring, 16–25.09) before anything was decided: the 02:00 sweep runs on **one** pod
  at about one core for 13–31 minutes, growing with the site, with peaks of 2.2. The HPA (CPU 70 %
  of the request, memory 80 %, a 60 s scale-up window) added replicas at 02:01 on almost every night
  and removed them at 02:19–02:36, sometimes mid-build. A replica started after 02:00 takes no part
  in that night's sweep, and a gRPC session stays on the pod that opened it, so those replicas did
  nothing. The builder pod's memory stays at 1.5–1.76 GiB for the rest of the day, since the heap does
  not shrink (an idle pod holds 0.65–0.7 GiB). That memory scaled the deployment up on 17.09, and it
  timed every scale-down of the week. **`k8s/base/hpa.yaml`** drops the memory metric and raises
  `behavior.scaleUp.stabilizationWindowSeconds` from 60 to **3600**. For scale-up the HPA takes the
  lowest recommendation in the window, so it adds a replica only after a whole hour above target. The
  price, written beside the key, is that a real overload waits the hour too. The ingest headroom is
  `minReplicas` (2 in prod), which the ticket had already ruled must stay. Scale-down is unchanged.
  **Rejected**: raising the CPU request to cover the sweep (about two cores reserved all day for 30
  minutes of use; Autopilot bills by request) and raising the utilization target (dev's single
  replica runs the sweep at 200 %, so a target above that is one real load never reaches).
  **No PriorityClass, and the evidence settled the ticket's open question.** All five forge
  preemptions in 30 days, and bitbi's twelve, were by GKE system pods: kube-dns, konnectivity-agent
  and gmp-operator. GKE runs these at `system-cluster-critical` (2e9), and a user class is capped at
  1e9. A class of ours would have prevented none of the preemptions. On the cluster shared with
  bitbi, its only effect would be to let forge preempt bitbi. The dev patch's requests (500m/2Gi,
  limits 2000m/3Gi) stay: they cover idle and the memory peak, and the sweep uses the burst limit.
  **Guard**: `HpaScalingPolicyDeploymentTest` (fast gate, every file under `k8s/`). The backend HPA
  has only a `Resource/cpu` metric, and the base declares exactly that one. Every declared scale-up
  window is at least 1.5 x the longest measured sweep (2790 s), and the base must declare one.
  No manifest declares a `PriorityClass` or a `priorityClassName`. Mutation-proven: a memory metric
  in the dev patch, a 1800 s window in the base, a 60 s window in the stage patch and a
  `priorityClassName` on the Deployment each redden their own case. The pre-commit hook's `k8s/*`
  branch runs it. All three overlays render with `kubectl kustomize`. **Not in the PR**: the DoD's
  night on dev after the deploy needs a `deploy-dev/*` tag, a human step. No production code, REST,
  gRPC, proto, DTO, migration (**V60 stays next**), `specs/NNN-*`, configuration-key, metric, S3-key
  or frontend change. See `deploy/gke/README.md` ("Scaling and pod priority") and
  `docs/delta-client-v2-guide.md` ("The nightly build does not scale the deployment").
- unused-import-lexer-cases: The unused-import scanner's lexer has tests of its own, on synthetic
  sources (issue #357, a MINOR from the architecture review of PR #354). `UnusedImportConventionTest`
  (#352) replaces the `-Xlint:unused` that `javac` 25 no longer accepts, and its one test walked the
  live `src/main/java` and `src/test/java`. That walk can only see a lexer that reports **more**: a
  false positive demands deleting a live import and goes red on today's tree. The dangerous
  mutations all report **less** — a comment no longer blanked, a literal that swallows the code after
  it, the tail of a qualified name read as a use — and under them the live tree stays green while the
  next unused import slips through. The new nested `Lexer` class drives `stripComments` and
  `unusedIn` (now package-private) over synthetic sources. A name only in a `//`, block or Javadoc
  comment is unused. An import followed by a `// comment` on its line is still an import. An import
  line inside a block comment is none, and the line count is kept. String, character and text-block
  literals come back whole with `//`, `/*`, quotes and escapes inside, and do not swallow the code
  after them. `new a.b.Widget()` is not a use of `Widget`. A name only inside a literal **is** a use:
  that is the recorded false negative, pinned rather than fixed, since fixing it would demand deleting
  an import whose name happens to sit in a string. The fixtures are built line by line from string
  literals, not text blocks, because a text-block line reading `import a.b.Widget;` strips to an
  import line of the test file itself and the walk would report it. **Mutation-proven**, eight ways,
  each reddening a synthetic case: `//` or block comments not blanked, the character, string or
  text-block branch removed, escapes ignored, literal contents blanked, a tail after `.` counted as a
  use. The walk stays green under five of the eight (block comment, character literal, text block,
  escape, qualified tail), which is what the ticket was about. The walk itself is unchanged and still
  goes red on a planted unused import. Test only: no production code, REST, gRPC, proto, DTO,
  migration (**V60 stays free**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change.
- wave-dispatcher: `/wave` — an autonomous dispatcher whose planning is a script, ported from zmanly
  and bent to this repository (issue #358): `.claude/commands/wave.md` (coordinator), `.claude/agents/task-runner.md`
  (one executor per ticket, answering with a `WAVE-RESULT` block), `scripts/wave.sh`
  (plan/refill/begin/add/mark/status/verify/end/budget/health) and `scripts/board.sh` `items`,
  `field <n> Size`, `sweep [--fix]`. The ceiling stays **three**, the pool is `Backlog` + `Ready` with
  any milestone, priority is the `priority: *` label, overlap keys come from «Что тронет» (file names
  plus `flyway`/`specs`/`proto`/`stand`), each ticket's base is `issue-base.sh`'s answer, merge goes
  through `pr-merge.sh`, and a rebase renumbers a Flyway migration a neighbour took. The budget rule
  stops recommending `gh api rate_limit` (it reports `used: 0` for GraphQL after points are charged) in
  favour of `scripts/wave.sh budget`; `/task` reads a block in three cases, assigns before moving a
  card, re-reads the printed column and returns the card to `Blocked`/`Ready` before reporting a stop.
  Tests: `BoardScriptTest` (items, field, sweep) and new `WaveScriptTest`, both mutation-proven. No
  production code, migration (**V60 stays next**) or contract change. The full entry is in `CLAUDE.md`;
  see `docs/cr-wave-dispatcher.md`.
- s3-orphan-dev-deleting: The S3 orphan sweep (#158) deletes on dev instead of only reporting
  (issue #351). It had run in dry run since #158 shipped, and each night about 88 more objects piled
  up under `checkpoints/{fyt-new}/`: one whole superseded generation, 87 snapshots plus a ~275 MB
  frame. Nothing else removes them. **The report was read before the flag was set**, as the dry-run
  default asks. The sweep's log lines and a full listing of the bucket's `checkpoints/` agree:
  352 candidates are 4 old `seq` sets × 88 objects. Every one sits below the committed pointer
  (read from the build's own "Merged … at seq" line and the retention line that follows it) and is
  older than 24 h. The live set appears in no sample. The 8 objects of a prefix with no site row
  are held back, and one site keeps a pre-reset epoch shielded by the `seq >= pointer` guard.
  Retention's segment prefix holds exactly its audit window of 20, so the batched `DeleteObjects`
  both paths use really deletes on GCS's S3 interop. The analysis is on #351.
  `k8s/overlays/dev/configmap-patch.yaml` sets `DELTA_S3_ORPHAN_DRY_RUN: "false"`.
  `reclaim-unknown-sites` stays false, and a site-less prefix is removed by hand. **Stage and prod
  keep the dry run** until their own report has been read.
  **Guard**: `S3OrphanSweepDeploymentTest` (fast gate) scans every file under `k8s/` and checks four
  things: the dev overlay turns the dry run off; the ConfigMap keys are the placeholders
  `application.yml` binds, since a renamed placeholder would leave the manifest configuring nothing;
  no other manifest turns the dry run off; and no manifest sets `reclaim-unknown-sites` true, in
  either the placeholder or the relaxed-binding spelling. The reader handles map entries, `KEY=value`
  literals and both env-entry forms, and a `valueFrom` counts as unresolved, so the guard fails
  closed. Mutation-proven: `"false"` in the stage overlay reddens the stage/prod case, and
  `RECLAIM_UNKNOWN_SITES: "true"` in the base reddens its own. **The pre-commit hook** ran only
  `ParquetScratchOrphanSweeperTest` on a k8s-only commit. It now runs every manifest guard: that
  one, `ParquetScratchCeilingBudgetTest`, `ContainerTimeZoneContractTest` and the new test.
  **Not in the PR**: DoD item 3 (`reclaimed{prefix=checkpoints}` > 0 and `delete-failed` = 0 the
  night after the deploy) needs a `deploy-dev/*` tag, which is a human step. No production code,
  REST, gRPC, proto, DTO, migration (**V59 is taken, V60 stays next**), `specs/NNN-*`, metric,
  S3-key or frontend change. One configuration **value** changes, in one overlay. See
  `docs/delta-client-v2-guide.md` ("Objects no row references are reclaimed").
- gradle-wrapper-jdk-25: The Gradle wrapper is **9.8.0**, because 9.0 cannot start on JDK 25
  (issue #352). Java 25 support in Gradle begins at 9.1.0; this repository compiles on
  Java 25 and the machine that opened the project had no older JDK, so IntelliJ refused
  every `oracle-25*` path it checked. Boot 4.1 accepts the whole 9.x line. `build.gradle.kts`
  gains one test input, `gradle/wrapper/gradle-wrapper.properties`, so a wrapper-only edit re-runs
  `test`. The only Gradle 9.8 diagnostic that appears is
  `Configuration.setVisible` from `com.google.protobuf` 0.9.6, scheduled for removal in
  Gradle 11 — not project code, left alone (#304 chose that plugin).
  `javac` 25 dropped `-Xlint:unused`, so 91 unused imports in 62 files were invisible to
  the compile. They are deleted, and `UnusedImportConventionTest` fails when a non-star
  import's simple name is not an identifier in the file (a hit that is only the tail of a
  fully qualified name does not count). `GradleWrapperJdkTest` fails when the wrapper is
  below 9.1.0. Unused locals and library deprecations stay: the compiler no longer lists
  the first, and the second includes the bucket4j `Refill` #299 left on purpose.
  No REST, gRPC, proto, DTO, migration (**V60 stays free**), `specs/NNN-*`, configuration-key,
  metric, S3-key or frontend change.
- checkpoint-site-claim: One replica builds a site's checkpoint at a time (issue #345). The nightly
  cron fires on every replica at the same second, and the path's guards — `CheckpointScheduler`'s
  `ReentrantLock` and the fold budget (#178) — are per JVM. On the test cluster, with HPA at three
  replicas at night, three pods built one site's first checkpoint: the same 275 MB frame uploaded
  three times, and two builds ending on `uk_checkpoint_site_table`, logged as a failure and
  persisted as the site's `FAILED` abort before the winner published. On the following nights two
  incremental builds of one site both completed without error, each pruning behind the other.
  `CheckpointEpochGuard` compares the baseline epoch, which both builds share, not who owns the
  site. **The owner's decision (option A on the ticket): a per-site claim with a lease.** The rejected
  options were a session advisory lock (it holds a connection for minutes), ShedLock (too coarse,
  `lockAtMostFor`, a dependency) and a dedicated pod (infrastructure, and two leaders during a
  rollout). **V59** adds `site_sync_state.checkpoint_claim_token` / `checkpoint_claim_expires_at`.
  Each is taken by one native upsert in its own short transaction, timed by the database's UTC clock
  (#286), and renewed or released only by the holder's token. The upsert creates the row for a
  site that has none, so no build runs unclaimed. **Neither column is mapped on the entity**: every
  other writer of this row saves the whole entity, and a snapshot read before the claim would write
  it back (#245). New `CheckpointSiteClaim` wraps a visit, so the claim lives **in the callers,
  not in `CheckpointService`**. The claim then covers the prune that follows the build, is still
  taken before the fold budget and every read, and `CheckpointServiceTest` runs untouched. The
  scheduler uses `runIfFree`: a claimed site is skipped with no WARN, no abort, no spent attempt and
  no prune, and one INFO line per pass counts the skips. So the replicas divide the sweep instead of
  repeating it. A claim statement that throws costs that site, not the tick. The forced rebuild uses
  `runWhenFree`, which waits up to new `delta.checkpoint.claim-wait-seconds` (600) and is
  shutdown-aware. A spent wait settles as `DEFERRED` with its own text and releases the flag; a
  shutdown keeps it (#162). After the wait the rebuild runs even if another replica has since
  settled the flag — one redundant, serialized rebuild in the double-resume case, which is stated
  rather than guarded. The lease — new `delta.checkpoint.claim-lease-seconds` (600, refused below 1
  by name) — is renewed every third of its length on a daemon thread `checkpoint-site-claim-lease`,
  the `batch-parquet-lease` precedent. It measures liveness, not build length (first builds take
  10–30 minutes), and a pod killed mid-build by scale-down or preemption loses the site when the
  lease lapses. It is a lease, not a fence: a holder stalled past the whole lease can overlap with
  the replica that took the site over. That is the pre-#345 behaviour, correct and wasteful, and the
  renewal that notices logs it at WARN. `BackgroundConnectionDemandTest` counts the new thread
  (**35 → 36**, `Hold.SHORT`), and `ScheduledTaskInventoryTest` now gives every `@Scheduled` task a
  replica verdict with its reason (`COORDINATED` / `IDEMPOTENT` / `POD_LOCAL`). It pins the two
  coordinated tasks that carry state: the checkpoint tick takes the claim, and batch retention
  re-locks each candidate `FOR UPDATE SKIP LOCKED` (#344), which is why it is not under this claim.
  **Not taken, and recorded on the ticket**: clearing a stale `last_checkpoint_build_abort` on a
  successful build. #224 deliberately keeps those columns as history once the pointer moves, and
  pins that in `SiteSyncStateCheckpointBuildAbortTest`; the UI reads them only at pointer 0.
  **Tests**: `CheckpointSiteClaimIntegrationTest` drives the real statements (foreign token cannot
  renew or release, expired lease taken over, a whole-entity save leaves the claim, two racing
  threads → one winner). It also covers the DoD scenario: a second `CheckpointScheduler` holds the
  site while the application's own ticks, and the site is skipped without WARN, ERROR or abort, then
  built once. Mutation-proven: letting a live claim be re-taken reddens five of its cases, and
  building outside the claim reddens the three new `CheckpointSchedulerTest` cases. No REST, gRPC,
  proto, DTO, metric, S3-key, `specs/NNN-*` or frontend change; **V59 is taken, V60 is next**. See
  `docs/delta-client-v2-guide.md` ("One replica builds a site").
- batch-delta-totals: A batch keeps its Delta v2 session totals, so Upload History and Batch Detail
  stop shrinking once retention prunes the segments they were computed from (issue #346, seen on
  `fyt-new` the morning after a wipe: an 87-table, 5 012 611-record snapshot read as 17 tables once
  the nightly checkpoint had pruned everything but the audit window). Records, tables, per-table
  counts and seq range were recomputed from `changelog_segments` on every read
  (`aggregateByBatchIds` for the list, `findByBatchId` for the detail), and a segment is a working
  unit of the queues and of retention, not a record of history. **V58** adds `batches.total_records`,
  `table_count`, `table_stats` (JSONB, the shape of a segment's `stats`), `first_seq`, `last_seq`, all
  nullable; `session_mode` (V47) already existed.
  **Added seal by seal, not computed once at `SessionEnd` — the one point where this departs from the
  ticket's wording, and the reason is the ticket's own bug one level up**: a `CONTINUOUS` session
  lives for hours, its seals commit and advance the watermark, so the 02:00 checkpoint and the prune
  after it can delete a session's first segments while it is still running, and a sum taken at the
  end would miss them. `DeltaSessionCommitTransaction` therefore adds each segment in the transaction
  that writes its row: `commitSegment` (a seal), `commit` (the tail) and, for a re-baseline, the
  provisional segments it is about to publish — read with `findProvisional` just before the flip,
  since they are uncounted while invisible (033). The call sits after `advanceWatermark`, so the lock
  order stays `site_sync_state` → `batches`.
  **The write takes no part in `@Version`, which is the 030 lesson applied rather than rediscovered.**
  `BatchLifecycleService.recordDeltaSegments` reads the batch `PESSIMISTIC_WRITE`, adds in the
  domain (`Batch.recordDeltaSegment`) and writes the five columns with a targeted JPQL update
  (`storeDeltaTotals`), which, like `touchActivity`, bumps no version: a whole-entity save would make
  every seal compete with the timeout sweeper and a cancel for the version and throw
  `OptimisticLockingFailureException` into the ingest path. The five columns are `updatable = false`
  on `Batch`, so a transition flushing a batch it loaded before a seal cannot write old totals back
  (#245's clobber) — and `storeDeltaTotals` is their only writer.
  **`total_records IS NULL` means "not tracked" and stays so.** `Batch.start` initializes zeros; a
  row from before V58, or one a pre-V58 pod starts during the rolling deploy, keeps `NULL`, and
  `recordDeltaSegment` is a no-op on it — counting only its later segments would store a partial total
  that reads as the whole. The columns have no default for the same reason: a default of 0 would mark
  every row an old pod inserts as tracked while nothing ever adds to it.
  **Read side — the ticket asked for the choice to be recorded**: a finished, tracked batch reads its
  stored totals; an `IN_PROGRESS` batch and an untracked one read their segments exactly as before.
  Running batches stay on the segments because a re-baseline's seals are provisional until the flip,
  so the stored totals would show nothing for the hours a large snapshot uploads, while
  `aggregateByBatchIds` shows the progress it always did; the list query asks the segments only for
  those rows. **And V58 backfills** the finished batches that still have published segments, in SQL
  over the same `stats` shape (`jsonb_each` + `jsonb_object_agg`), so what they show today stops
  shrinking; `IN_PROGRESS` rows are left alone, since an old pod may still be writing them, and a
  batch already partly pruned keeps what remained — that loss predates the migration.
  A tracked finished session that recorded no segment stores 0 tables and is mapped to no totals, the
  rendering an empty session always had; its detail now shows the session `mode` where it showed none.
  **Tests**: `BatchTest` (accumulation, merge, min/max range, a segment without stats, an untracked
  batch left alone), `BatchLifecycleServiceTest` (locked read, targeted write, **no** `save`),
  `DeltaSessionCommitServiceTest` (seal, tail, re-baseline publishes, lock order, empty session),
  `BatchHistoryServiceTest` (stored vs segment read per row); three existing list tests now stub the
  projection's totals as `null` — Mockito's default `0L` read as a tracked batch, and those tests are
  about the segment path. `ChangelogRetentionIntegrationTest` (window 0) drives the real commit,
  checkpoint and `prune`: a finished session shows the same list row and detail after every segment
  is pruned, a session whose first seal is pruned while it runs still ends with every record, and an
  untracked batch keeps reading its segments. `SegmentedRebaselineIntegrationTest` pins the totals of
  a snapshot whose two seals were published at the flip, and `JsonbColumnCharacterizationIntegrationTest`
  gains the column (write through `storeDeltaTotals`, read of a `NULL` row). Mutation-proven: reading
  the segments for every batch reddens both prune tests and three unit tests; dropping the per-seal
  `recordDeltaSegments` reddens both prune tests and the seal unit test; not counting the published
  provisional segments reddens the re-baseline test and its unit twin. No REST route, DTO shape, gRPC, proto, configuration-key,
  metric, S3-key or frontend change; **V58 is taken, V59 is next**. See
  `docs/delta-client-v2-guide.md` ("A batch's history outlives its segments").
- batch-retention-transaction: Batch retention deletes again — it had deleted nothing in production
  since `d4ae8ca4` (issue #344). `BatchRetentionService.cleanupSiteInDb` was a `protected`,
  self-invoked `@Transactional` — inert, the #164 shape — so the nightly pass ran its bulk deletes
  with no transaction and every expired batch failed with `TransactionRequiredException`, nightly,
  while batches, uploads, segments, SQL generations and batch Parquet accumulated without bound and
  #212's "outer horizon" (`delta.retention.segments.deleted-pending`) never fired. The tests could
  not see it because both integration methods carried `@Transactional`, standing in for the missing
  one. **New bean `BatchRetentionTransaction`, one transaction per batch rather than per site**:
  the pass records a failing batch and moves on, which one site-wide transaction cannot do (after
  the first SQL error PostgreSQL refuses the rest, rolling the whole site back). Each transaction
  re-locks its batch with the shared candidate predicate (`lockCleanupCandidate`,
  `FOR UPDATE SKIP LOCKED` — the old listing's lock ran outside any transaction and was released at
  once), deletes the rows, segment rows included via `deleteMetadataByBatchId`, and returns the
  object keys; it **refuses to run without a transaction**. `BatchRetentionService` is a
  non-transactional orchestrator that **refuses a caller's transaction**, deletes a site's objects
  after its batch transactions committed (segment objects now leave there too and are counted in
  `deletedFiles`), and counts `deleted-pending` only after a commit. **Owner decision 1**: the
  candidate predicate, one text shared by listing, lock and dry run, excludes a batch with
  `uploaded_files` while its site has no `checkpoints` row — for such a site the historical CSVs are
  the only Bit BI baseline (`CheckpointFileQueryService` fallback), and HTTP ingestion's removal
  (#032) made every v1 batch older than the 45-day default. **Owner decision 2** is the rollout:
  park the cron on `0 0 0 31 2 *` before the deploy, `dryRun` through `POST /api/v1/batches/cleanup`,
  then restore `0 0 2 * * *` — the first working night takes the whole backlog (1000 per pass).
  Other self-invoked `@Transactional` in `batch/application`: checked, none needs a change.
  Integration tests call `runCleanup` as the scheduler does (red on the old code with the production
  error); mutation-proven — dropping `@Transactional` from `deleteBatch` reddens four integration
  tests and the proxy-shape unit test, neutralising the checkpoint clause reddens the v1-kept and
  dry-run cases. No REST route, DTO shape, gRPC, proto, migration (**V58 stays free**),
  configuration-key, metric-name, S3-key or frontend change. See
  `docs/cr-batch-retention-transaction.md`.
- migration-lands-in-develop: The Spring Boot 4.1 migration branch lands in `develop` as a **merge
  commit**, not a squash — the one recorded exception to Rule 1 (issue #305). `migration/spring-boot-4.1`
  carried nine tickets (#299–#304, #319, #320, #336), each already squashed into that branch by its own
  PR; squashing the branch again would turn a framework upgrade that moved Framework, Security,
  Hibernate, Jackson and protobuf in separate steps into one commit that `git bisect` cannot look
  inside, which is exactly when bisect is wanted. The decision was the ticket's open question and was
  taken by a human on 2026-09-18; the landing itself is done by hand (`gh pr merge <pr> --merge`, then
  the branch deleted over REST), because `scripts/pr-merge.sh` (#332) refuses a PR whose head is a
  long-lived branch by design. **Every other ticket still squashes** — this is the exception Rule 1
  already names ("its own ticket decides"), not a change of the rule.
  **Before the PR, `develop` was merged into the branch** (nine commits: #297, #296, #308, #316, #321,
  #310, #326, #332, #334), in that direction and as a merge commit, so the conflicts are resolved once
  on the branch rather than inside the landing. Three files conflicted. The two journals were
  interleaved **by merge time** — the same order in `CLAUDE.md` and `AGENTS.md`, which is what
  `AgentJournalConsistencyTest` holds — and the sync removed a stray `||||||| 91b14924` diff3 line
  that `develop` itself had committed into both journals (the second such leftover after #212's round
  2). `ErrorAdminControllerTest` took both sides' imports. **One file needed porting to Jackson 3
  although it merged cleanly**: #321's `DeviceErrorContractTest` built a Jackson 2
  `com.fasterxml.jackson.databind.ObjectMapper` — it still compiled, since Jackson 2 stays on the
  classpath through `json-schema-validator` and `jjwt-jackson`, which is precisely why only a read of the incoming code
  finds it — and now uses `tools.jackson`, like every other test after #302. The rest of `develop`'s
  code (the `CheckpointService` split, the `ErrorLoggingService`/`ErrorLog` signature removals,
  `scripts/pr-merge.sh`) built and passed on Boot 4 unchanged.
  **Flyway**: neither side added a migration since the branch point, both end at V57, so there is no
  number collision; **V58 stays free**. `integrationTest` ran green in UTC and in `Asia/Jerusalem`.
  The dev smoke (Auth0 sign-in, a Windows-client Delta session, Bit BI `/sql-changes`, a Parquet
  Export download, Swagger UI, `/actuator/prometheus`) is a human step recorded in the PR. No REST,
  gRPC, proto, DTO, migration, configuration-key, metric, S3-key or frontend change beyond what the
  nine migration tickets already recorded.
- mvc-error-response-status: A Spring MVC exception that carries its own HTTP status answers it, not
  the catch-all 500 (issue #336, found working #320). `GlobalExceptionHandler`'s
  `@ExceptionHandler(Exception.class)` runs before `DefaultHandlerExceptionResolver`, so every MVC
  exception with no handler of its own answered 500 "An unexpected error occurred" with an ERROR stack
  trace — a client's mistake read as a server fault by a client that retries 5xx and by an alert on
  ERROR. #320 closed one member (`HttpMessageNotReadableException`); reachable today were two more,
  **415** (`HttpMediaTypeNotSupportedException`, a body whose `Content-Type` the route does not read)
  and **406** (`HttpMediaTypeNotAcceptableException`, e.g. `Accept: application/json` on `/sql-changes`,
  which produces `text/plain`). **One path over `org.springframework.web.ErrorResponse`, not a handler
  per type** — every such Spring exception implements it and carries its status, so the types
  unreachable today (a missing `@RequestHeader`, multipart, an async timeout) and any a later Spring adds
  are closed with them. `@ExceptionHandler` takes only `Throwable` types and `ErrorResponse` is an
  interface, so the branch sits **inside** the catch-all; every more specific handler
  (`ResponseStatusException`, `NoResourceFoundException`/`NoHandlerFoundException`,
  `HttpRequestMethodNotSupportedException`, `MethodArgumentNotValidException`, #320's — all
  `ErrorResponse` too) still wins, because Spring picks the closest declared type and `Exception` is the
  farthest; each is pinned by a test that tells its answer from the generic one. Such an exception
  answers its own status and headers (a 415 carries `Accept`) with the standard `ErrorResponseDto`: a
  4xx with its `ProblemDetail` detail — Spring's client-facing text naming the media type or header at
  fault, never a Java type or the cause's message — and one WARN without a stack trace; a 5xx (an async
  timeout is 503, not 500) with the reason phrase only and an ERROR, since it is still ours. **One case
  had to be decided rather than inherited**: a JSON route asked for `text/plain` only fails with 406,
  and writing the JSON error body into that response fails again — Spring's resolver then logged
  "Failure in @ExceptionHandler" with a stack trace before answering the same 406 bare — so a client
  whose `Accept` admits no JSON (`application/json` or `application/*+json`) gets the status alone; an
  `Accept` that does not parse is left to Spring, which copes. Tests are real requests for 415 and both
  406 shapes, and thrown exceptions for the rest; mutation-proven — without the branch nine tests go
  red, and dropping the annotation of any one specific handler reddens its own guard. Client guides:
  **needed** and done (`docs/device-flow-client-guide.md` gains 406 and 415, `docs/bitbi-integration.md`
  406). No REST route, gRPC, proto, DTO shape, migration (**V58 stays free**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change.
- errorlog-factory-full-signature: `ErrorLog.create` has one factory, and it takes the severity
  (issue #334, found working #326). #326 removed the severity-less overloads from
  `ErrorLoggingService`; the same shape lived one layer down, in the domain factory — an 8-argument
  `create` whose whole body was the 9-argument one with `ErrorSeverity.ERROR`, i.e. #321's mechanism
  (two valid signatures differing by one argument, the shorter substituting `ERROR`) waiting for its
  first production caller outside the service. **Counted before deciding**: the 8-argument form had
  **no** production caller — `ErrorLoggingService`'s two calls already pass the severity — and 50 test
  callers across `ErrorLogTest` (18), `ErrorAdminControllerTest` (14), `ErrorLogExportServiceTest`
  (9), `ErrorLoggingServiceTest` (5) and `BatchHistoryIntegrationTest` (4); `ErrorLogRepositoryTest`'s
  13 already used the full form. **Deleted rather than kept as a test convenience** (the ticket's
  option 1, #326's shape): the convenience is in the full signature already, since `null` is stored
  as `ERROR`. The 50 calls were moved, not deleted, and pass `ErrorSeverity.ERROR` explicitly — the
  value they always had, now visible. `ErrorLogTest` gains the tests the factory never had — a passed
  `CRITICAL`/`WARNING`/`INFO` is stored, `null` is stored as `ERROR` — and
  `everyPublicFactoryTakesTheSeverity`, the factory twin of #326's service guard: any public static
  method of `ErrorLog` returning an `ErrorLog` without an `ErrorSeverity` parameter fails it.
  Mutation-proven both ways: restoring the overload fails the guard, and the factory storing `ERROR`
  instead of its argument fails the three non-`ERROR` cases plus three `ErrorLoggingServiceTest`
  cases. The `null` → `ERROR` default is enforced twice (factory and constructor), so its test pins
  the outcome, not the place — said in its Javadoc. No production behaviour, REST, gRPC, proto, DTO,
  migration (**V58 stays free**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change.
- unreadable-body-400: A request body the server cannot read answers **400**, not 500, and Jackson 3's
  `FAIL_ON_TRAILING_TOKENS` is accepted now that it can (issue #320, found by #300's characterization
  and made a precondition by #303). `GlobalExceptionHandler` had no handler for
  `HttpMessageNotReadableException`, so broken JSON, a missing body, an unknown enum value
  (`"severity":"warning"` — enums bind by name, case-sensitive) or the wrong JSON shape reached the
  catch-all: 500 "An unexpected error occurred" and an ERROR with a stack trace. A client's error read
  as a server fault in two places at once — to a client that retries 5xx (the Windows extractor does)
  and to an alert on ERROR. It is now a 400 with the standard `ErrorResponseDto`, logged as **one WARN
  line without a stack trace** that keeps the parser's own text for the operator.
  **What the client is told is the one part that needed a decision.** The ticket asked for a message
  that does not expose the parser's internals, and the parser's text is exactly what it must not
  carry: Jackson's message names the Java type it was building, quotes a source excerpt and echoes the
  rejected value. A fixed message alone would have been safe and unhelpful, since the client then cannot
  tell which of its fields was refused. So the message is `Malformed request body`, followed by
  `at '<path>'` when Jackson names the value that did not bind (`at 'severity'`, `at 'items[1].grade'`).
  The path is built from `JacksonException.getPath()` references, **not** from `getPathReference()`,
  which prefixes each step with a Java type name — the mutation that proves the difference (return
  `getPathReference()`) turns two contract tests red. A path is the client's own vocabulary, the field
  names it sent; a syntax error or a missing body has none, and the message then stops at
  `Malformed request body`.
  **The second half is the `FAIL_ON_TRAILING_TOKENS` pin of #303, which existed only because of the
  first.** #303 kept `spring.jackson.deserialization.fail-on-trailing-tokens: false` for one reason:
  refusing trailing content surfaced as a 500. With a 400 the reason is gone, and the pin was hiding a
  defect of its own — a second concatenated JSON document was dropped silently. The key is removed from
  `application.yml`, the `JacksonHttpDefaultsContractTest` verdict moves from PINNED to ACCEPTED, and
  `trailingTokensAreIgnored` (201) becomes `trailingTokensAreRefused` (400), with trailing whitespace
  still accepted (201) so the line a trailing newline must stay on is pinned too.
  `fail-on-null-for-primitives: false` **stays pinned** whatever the status: refusing it would reject a
  body the generate-SQL routes accept from shipped clients today, and a 400 is still a refusal.
  **Deliberate behaviour changes to #300's characterization, named rather than slipped in:**
  `unreadableBodyAnswers500` → `unreadableBodyAnswers400` (full `WireJson` body, path included), and the
  unreadable control inside `nullForAPrimitiveBooleanReadsAsFalse` moves 500 → 400.
  `GlobalExceptionHandlerContractTest` (fast gate, standalone MockMvc) adds four cases — the status and
  body for four kinds of unreadable body, no leak of parser text, type names or the rejected value, the
  nested and indexed path, and the WARN-not-ERROR log — each red against the missing handler.
  **Not taken, and filed:** the other Spring MVC client-side exceptions — an unsupported
  `Content-Type`, a missing required header, an unacceptable `Accept` — still reach the catch-all and
  answer 500 the same way; that is a question about every route and is its own ticket, **#336**.
  No REST route, gRPC, proto, DTO shape, migration (**V58 stays free**), `specs/NNN-*`, metric, S3-key
  or frontend change; one configuration key is removed (`fail-on-trailing-tokens`). Client guides
  updated (`docs/postgres-delta-client-development-guide.md`, `docs/device-flow-client-guide.md`: a 400
  on an unreadable body is not to be retried). See `docs/cr-spring-boot-4-1.md`.
- remove-upload-history-cache: The two Upload History caches and Redis are gone, because neither cache
  ever held a value and making them live would have been wrong (issue #319, filed by #300 on this
  branch). `batch-details` (`BatchHistoryService.getBatchDetails`) was conditioned on `#result`, which
  a `condition` evaluates **before** the call, where it is undefined, so nothing was stored;
  `batch-first-page` sat on `fetchFirstPage`, a `protected` method reached through `this`, which the
  proxy never sees. Since #302 the serializer half of the ticket no longer held on this branch — the
  Jackson 3 serializer writes `java.time` — so the two caches were inert by their annotations alone.
  **Decided by the owner: delete rather than repair**, and the arguments are the part worth keeping.
  Production has had no cache since 008, so removing it changes no behaviour. **A live
  `batch-details` would have been a cross-account leak**: its key was the batch id alone while the
  owner check runs inside the method, so an entry cached from the owner's read answered any account
  that knew the id — proven, not argued: with `condition` turned into the `unless` it meant,
  `BatchHistoryWithoutCacheIntegrationTest.ownerCheckRunsOnEveryRead` goes red because the other
  account's read no longer throws. "A COMPLETED batch is immutable" was false as well — deletion,
  retention and a site wipe all remove it — so a live cache needed eviction from three subsystems. And
  a five-minute first page on a monitoring screen, where a CONTINUOUS session is one batch growing for
  hours, is a stale list rather than an optimization; the "~80% less DB load" in `CacheConfiguration`
  was never measured. **Redis went with the cache**, because it was its only user (rate limiting is
  Caffeine, used directly): `spring-boot-starter-data-redis` and `-cache` are out of the build, so Boot
  no longer builds a connection factory or a `redis` health contributor for a store that held nothing;
  `spring.data.redis` is gone from `application-{dev,prod}.yml`, the Redis Testcontainer and the CI
  `redis` service are gone, and so are `k8s/overlays/dev/redis.yaml`, the `SPRING_DATA_REDIS_*`
  ConfigMap keys, the compose/devcontainer/Conductor Redis services and the Redis lines of the living
  docs. **Not done here, and filed**: Memorystore in `infra/` (Terraform, stage/prod), the
  `forge-redis` already running in the dev cluster (`kubectl apply -k` does not prune), and the dormant
  AWS path's `REDIS_PASSWORD` — **#335**. Tests: `NoSpringCacheConventionTest` (fast gate) refuses a
  Spring Cache annotation in `src/main`, a Redis client or cache starter in the build, Spring Data
  Redis on the classpath and a `redis:`/`cache:` block in shipped configuration, and
  `BatchHistoryWithoutCacheIntegrationTest` holds the wired half — no `CacheManager` and no Redis bean
  in the context, the owner check on every read, and a second read of a detail and of the first page
  seeing a change made in between (both red under the "make it live" mutation). #300's
  `RedisCacheSerializationIntegrationTest` is deleted with the thing it characterized. No REST, gRPC,
  proto, DTO, migration (**V58 stays free**), `specs/NNN-*`, metric or frontend change; the Spring Cache
  **names** `batch-details`/`batch-first-page` disappear with it, and `/actuator/health` loses its
  `redis` component.
- pr-merge-script: The merge step of `/task`, `/merge` and `/github-issue-runner` is one script,
  `scripts/pr-merge.sh <pr> [--rebase]`, and it no longer reads `gh`'s exit code as its verdict
  (issue #332). `gh pr merge --squash --delete-branch` run from a worktree — the normal path of
  `/task`, whose step 3 always creates one, and of the dispatcher's `agents` mode — merged the PR on
  GitHub and *then* tried to clean up locally by switching to the base, which the main checkout
  already holds: `fatal: 'develop' is already used by worktree`, a non-zero exit, and
  `--delete-branch` done neither locally nor on the remote. With `deleteBranchOnMerge` off nothing
  else removes the branch (#310's `chore/310-form-base-branch` had to be deleted by hand), and the
  output reads as a failed merge, whose retry answers "not mergeable".
  **Option (a) of the ticket, as a script rather than three paraphrases** — the `issue-base.sh`
  reasoning: a copy of a rule in each command drifts silently. It merges with `--repo` and without
  `--delete-branch`, which `gh`'s help ties its local cleanup to, so no local git is touched; re-reads
  the PR over REST (0 GraphQL points — the merge itself is the one GraphQL call) and takes `merged`
  as the verdict, printing `gh`'s output as a warning when it exited non-zero after the merge landed;
  deletes `git/refs/heads/<head>` over REST and reads it back, a 404 being the only answer to
  "deleted" (a 422 from the delete means it was already gone). A PR already merged by an earlier run
  is not merged again — only its branch is removed. It refuses, before touching anything, a PR whose
  head is a long-lived branch (`develop`, `main`, `stage`, `release*`, `migration/*` — the final
  merge of a migration decides its own method, and its branch must not be deleted) and a PR closed
  without a merge; a head in a fork is merged and left alone. Exit codes: `0` merged + deleted, `1`
  not merged, `2` refused, `3` **merged, branch left** — never merge again. **Rejected**: (b) keeping
  `--delete-branch` and teaching every command to recognise that one `fatal` line (still the exit
  code as the verdict, still three copies); (c) enabling `deleteBranchOnMerge` — a human's repository
  setting, which would remove the branch but leave the misread exit code.
  **Tests**: `PrMergeScriptTest` runs the script against a stand-in `gh` that plays GitHub from
  fixtures and refuses `--delete-branch`, `gh pr view` and GraphQL — 18 cases, among them the #332
  failure itself (merge lands, `gh` exits 1 with the worktree `fatal`, the script still succeeds and
  deletes the branch). Mutation-proven: restoring `--delete-branch` reddens 7, taking the verdict
  from the exit code reddens the #332 case, dropping the long-lived-head guard reddens 5. The script
  is a declared input of `test` and the pre-commit hook runs `com.bitbi.dfm.documentation.*` when it
  changes. No production code, REST, gRPC, proto, DTO, migration (**V58 stays free**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change.
- error-logging-full-signatures: `ErrorLoggingService` has one signature per kind of log, and both
  take the severity (issue #326, recorded by #321 rather than folded into it). After #321 the four
  overloads without an `ErrorSeverity` — `logError` with and without metadata,
  `logStandaloneError` likewise — had **no production caller** (the only one, `DeviceErrorController`,
  passes `request.effectiveSeverity()`), and `ErrorLoggingServiceTest` was their only caller, one
  test each. Each one's whole body substituted `ErrorSeverity.ERROR`, and that overload **was** #321's
  mechanism: the controller took the shorter signature, both compiled, and a client's `WARNING` was
  stored as `ERROR` with nothing in the compiler or CI to notice. **Deleted rather than documented**
  (the ticket's option 1, the #165 shape) because the convenience they offered is already in the
  full signature: `null` is stored as `ERROR` by `ErrorLog.create`, so a caller with no severity to
  pass says so at the call site instead of getting one substituted behind it. The four tests moved to
  the full signatures, not deleted, and now assert the severity that reached the repository — with
  `WARNING`, `CRITICAL` and `INFO`, since an `ERROR` expectation cannot tell a passed severity from a
  substituted one — plus the `null` → `ERROR` case. A reflective guard,
  `everyPublicLogMethodTakesTheSeverity`, fails on any public `log*` method of the service without an
  `ErrorSeverity` parameter, so the overload cannot come back unnoticed. Mutation-proven both ways:
  restoring one overload fails the guard, and the service passing `ERROR` instead of its argument
  fails the three non-`ERROR` tests. `ErrorLog.create`'s own severity-less factory is deliberately
  untouched — a domain factory is outside this ticket's file list. No REST, gRPC, proto, DTO,
  migration (**V58 stays free**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change.
- jackson3-http-defaults: The HTTP API is on Jackson 3's own defaults, with two of them pinned back by
  name instead of all eighteen deferred by a flag (issue #303). #302 shipped
  `spring.jackson.use-jackson2-defaults: true`, which is a compatibility mode rather than a
  destination: it restores every Jackson 2 default at once, so each difference was inherited silently
  rather than accepted.
  **The population was measured, and the measurement is the part worth keeping, because the ticket's
  own list was both too long and too short.** Two probes: a bare `JsonMapper` differs from
  `builderWithJackson2Defaults()` in **18** features, but the mapper Boot actually builds for HTTP
  differs in **13** — Boot pins `WRITE_DATES_AS_TIMESTAMPS`, `WRITE_DURATIONS_AS_TIMESTAMPS`,
  `FAIL_ON_UNKNOWN_PROPERTIES` and both fast number parsers itself, whatever the flag says. So three of
  the six changes the ticket named (dates, durations, unknown properties) never reach this application
  at all, and eight it did not name do. With the flag off and nothing pinned, **2** of 2634 fast-gate
  and 2943 integration tests fail, both on the request side; all seven full-body `WireJson` templates
  of #300 — key order, `Z` on `Instant`, enums by name — are green untouched.
  **Pinned (2), and the deciding fact is the status code rather than the strictness.** Accepting
  `FAIL_ON_NULL_FOR_PRIMITIVES` or `FAIL_ON_TRAILING_TOKENS` turns a request that answers 404/201 today
  into a **500** — measured, not assumed: an unreadable body reaches the catch-all handler, so a
  client-side malformation is reported as a server error, which is the misreporting class this
  repository files tickets about. `ManualSqlGenerationRequestDto.forceFullGeneration` is the only
  primitive in any of the 22 `@RequestBody` types (#300's reflective inventory), and the frontend omits
  the field rather than sending `null`, so the exposure is external clients and scripts — the ticket's
  own recommendation, and it costs one key. Trailing tokens are the sloppier of the two to keep, since
  a second concatenated JSON document is silently truncated to the first; that is worth fixing **after**
  an unreadable body answers 400, which is a decision about every malformed-body route and is filed
  rather than taken here.
  **Accepted (11), each with the evidence rather than an assurance.** `SORT_PROPERTIES_ALPHABETICALLY`
  is the one that looks alarming and is not: records keep their creator order, so all 22 request
  bodies and every response DTO are unmoved, and the only getter-ordered JSON on the surface is the raw
  `Page<>` of `AccountPluginsController#listBatches` and `PluginAdminController#listBatchesWithoutSql`,
  whose `PageImpl` members really are reordered — invisible, because no JSON parser reads members by
  position, and their OpenAPI schemas never documented the envelope anyway. Both enum flags are
  invisible because **no enum in the repository overrides `toString()`**, so it is `name()` —
  `AdminActionType`, `ActionStatus` and `UserRole` carry a label that differs from `name()` and are safe
  for that reason alone, which is why a guard now holds it. `ONE_BASED_MONTHS` is a genuine change where
  it applies (`Month.SEPTEMBER` writes `8` under Jackson 2 and `9` under Jackson 3) and applies nowhere:
  no `Month`, `YearMonth` or `MonthDay` in any body. `WRITE_UTC_AS_OFFSET` has no `ZonedDateTime` or
  `OffsetDateTime` to act on, and `Instant` renders with a `Z` either way. `STRIP_TRAILING_BIGDECIMAL_ZEROES`
  has no `BigDecimal` and no `JsonNode` on the surface, and numbers in a free-form `Map<String, Object>`
  bind as `Double`, so the error-log metadata round trip echoes `2.50` as `2.5` in both modes.
  `ALLOW_FINAL_FIELDS_AS_MUTATORS`, `USE_GETTERS_AS_SETTERS` and `DETECT_PARAMETER_NAMES` are inert on
  records. `FIX_FIELD_NAME_UPPER_CASE_PREFIX` was measured to leave record component names alone,
  `s3Path`, `sQty` and `URL` included. `FAIL_ON_EMPTY_BEANS` can only turn a 500 into `{}`.
  **The decisions are a test rather than a paragraph.** `JacksonHttpDefaultsContractTest` carries all
  eighteen verdicts (13 decided plus the 5 Boot pins itself) with the evidence in the failure
  message, and asserts four things: the flag is absent from every configuration file — in the
  `SPRING_JACKSON_USE_JACKSON2_DEFAULTS` spelling too, since relaxed binding reaches the same property,
  and the #282 hazard is guarded, so the comment explaining the absence is not itself read as the flag;
  the mapper Boot builds **from the shipped `application.yml`** rather than from a copy of it carries
  every decided value; no enum overrides `toString()`; and — the assertion review round 1 asked for —
  **every default that actually differs between the two modes has a verdict at all**, so the table
  cannot quietly stop describing the API when a later Jackson adds a default. That last one was the
  round's finding turned into code rather than prose: the class Javadoc claimed to record all five
  defaults Boot pins itself while `DECISIONS` held three, and both fast number parsers lived only in
  the prose — a guard promising a guarantee it did not deliver. Red first on the first two; the enum
  guard and the completeness guard were each proven by mutation (a `toString()` on `SiteType`; a
  verdict deleted from the table, which the value check by construction cannot catch). **Round 2 then
  found the same overclaim one layer in, and it is the more interesting half**: a difference-based
  check is blind to a row that never differs, so the five Boot pins itself — the very population
  round 1 had just added — could each be deleted with nothing failing, while the Javadoc claimed to
  record all eighteen. They are named in `BOOT_PINNED` now, with the verdict count pinned beside them,
  and the reviewer's own mutation (deleting `USE_FAST_DOUBLE_PARSER`, which passed before) is red.
  The lesson worth keeping is that a guard derived from a diff can only ever hold what the diff can
  see. The behavioural half of the two pins is #300's `JsonRequestAcceptanceContractTest`, which goes
  red on the real 500s without them.
  No REST route, gRPC, proto, DTO shape, migration (**V58 stays free**), `specs/NNN-*`, metric, S3-key,
  cache-key or frontend change — no field name, type or Zod schema moves, and key order is not something
  a parser reads. See `docs/cr-spring-boot-4-1.md` ("Jackson 3 defaults").
- form-base-branch-hint: An issue form cannot carry a ticket's base, so the forms say so and the
  resolver is left alone (issue #310, filed by #298 when the forms of #309 reached `develop` after
  that ticket was taken). GitHub renders every form field as `### <label>` with its value beneath,
  so a form-filed body **begins** with a heading — and `scripts/issue-base.sh` reads only what is
  above the first one, which for such a ticket is nothing. A `Base branch` field would therefore be
  written, displayed, and silently unread: a migration ticket filed from the web UI would open its
  PR into `develop`, which is the one gap #298 exists to close.
  **Option (b) of the ticket, and the two premises that decided it were both corrections to the
  ticket's own statement of them.** First, **`Blocked by` is not affected at all**: `board.sh
  unblock` greps the whole body with newlines squashed to spaces (`scripts/board.sh`), and `/task`
  and `/github-issue` read it the same way, so the line works inside the form's «Что происходит»
  section — which is exactly where `task.yml` already tells a filer to put it. The ticket's "same
  story for `Blocked by`" is false, and a rule written on it would have added a second field for a
  problem that does not exist. Second, **option (a)'s real cost is not "a second reading rule" but a
  coupling to how GitHub renders an empty optional field** (`_No response_`): ignoring a section it
  cannot read restores the very silence the field was added for, and refusing it makes a change in
  GitHub's wording block every form-filed ticket at once — the resolver is called *before* a ticket
  is taken, so that failure lands on all of them. A required field defaulting to `develop` removes
  the coupling and puts a machine-read field with an always-identical answer in front of everyone
  filing any ticket. Against a path used zero times — the migration tickets #298–#305 were all filed
  with `gh issue create --body` — that is not worth the verified rule.
  **What ships**: a paragraph in the top `markdown` block of `task.yml` and `bug.yml` naming the
  mechanism, the exact line, and the instruction to add it as the **first line of the body** right
  after creation. It is deliberately **not** placed beside the `Blocked by` instruction in the
  «Что происходит» field description, which would be a trap: that line works inside a section and
  this one only above every heading, and a person reading the two together writes both in one
  place. `decision.yml` gets nothing — a design decision is not implemented on a branch and has no
  base. `markdown` blocks are display-only and never reach the body, so no ticket grows a section.
  **The hint and the resolver are held as one fact, not two.** `IssueBaseBranchScriptTest.IssueForms`
  takes the declaration **out of each form** (exactly one per file; a second copy is a second chance
  to disagree), resolves the `<name>` placeholder and requires the script to accept it above a
  form-shaped body — so a hint teaching a line the script refuses is red, and so is a deleted hint.
  From the other side, two cases pin the premise: a `### Base branch` section and a declaration
  written inside a form section both resolve to `develop`. Mutation-proven in both directions —
  lowercase the hint's declaration and the form case is red; implement option (a) in the resolver
  (scan the whole body for the section) and all three premise cases are red, the pre-existing
  below-heading case among them. `.github/ISSUE_TEMPLATE` is a declared input of the `test` task and
  a branch of the pre-commit hook, because a forms-only commit would otherwise leave `test`
  UP-TO-DATE and the guard would never run — the trap #298 and #311 both fell into.
  Documentation, forms and tests only: no production code, REST, gRPC, proto, DTO, migration
  (**V58 stays free**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change.
- gauge-weak-target-held: A gauge test holds the object its gauge reads, so the value stops turning
  into `NaN` when the collector runs (issue #316). `Gauge.builder(name, target, fn)` keeps `target`
  behind a **weak reference** — the registry never keeps alive the thing it reads — and six call
  sites in three classes wrote `new SomeMetrics(...).bindTo(registry)`, dropping the only strong
  reference on the same line. Alone each class passed; inside `./gradlew integrationTest`, one JVM
  with some 2900 tests and plenty of collections, `BatchParquetQueueMetricsTest` failed as
  `expected: <42.0> but was: <NaN>` on a branch whose diff had touched none of it — the #207/#226
  class, where the gate names an innocent test and costs a full investigation.
  **The fix is a field, not a local, and the difference is the point.** The binder lives on the test
  instance, which is reachable from the running frame for the whole method; a local the method never
  reads again is dead, and HotSpot is free to collect it where it stands although it is still in
  scope. `.strongReference(true)` was rejected as the ticket proposed it: it changes production code
  to hold a reference only the tests need.
  **The ticket's second half — are there more of this shape — found one the list did not name and
  cleared three.** `ParquetScratchBudgetTest` is the same hazard through a different registration:
  `delta.parquet.scratch.bytes` is built on the budget's own `liveBytes` field, the `budget` local is
  dead before most methods' closing `assertEquals(0.0, liveBytes())`, and that read would answer
  `NaN`. It gets the same field. **Review round 1 found the claim about a third file too broad and
  the hole real**, which is the part worth keeping: the first draft wrote that
  `SqlGenerationConcurrencyTest` and `SqlGenerationStreamingTest` are safe because the service whose
  semaphore the gauge reads is still in use after the read. That is true of
  `awaitSemaphoreQueueSize`, which polls while other threads hold the service, and of
  `SqlGenerationStreamingTest`, which only asserts the gauge *exists* and never reads its value —
  and false of `shouldShowZeroQueueSizeWhenNoWaiters`, whose service is created and never touched
  again, so `isEqualTo(0.0)` would meet `NaN`. The shape is #316 exactly, one registration form over
  (`meterRegistry.gauge(name, target, fn)` rather than a binder), and it is **fixed** rather than
  written down as accepted — the wording that no longer matched the code was how a permanent
  document would have started lying. It is also outside what the scan can see, since nothing is
  chained there. Cleared for real: `ComparisonMetrics` has no test at all, and in production its
  weak target is a repository bean the context holds.
  **The guard bans the shape that is wrong unconditionally and says what it cannot see.**
  `MeterBinderReachabilityConventionTest` scans `src/main/java` and `src/test/java` for a `.bindTo(`
  whose receiver is a **call rather than a name**: `bindTo` returns `void`, so such a binder is
  unreachable the instant the call returns and no liveness argument is needed. The wider property —
  the weak target strongly reachable at the *last* gauge read — is not statically decidable, so it is
  held by hand at the four sites above and each says so; the scan is honest about the gap rather than
  pretending to close it. It reuses `AsyncExecutorQualifierTest.strip` (literal mask included: this
  class's own fixtures are Java sources inside text blocks, which would otherwise report themselves).
  **The wired half is what keeps the ban from being a rule nobody can check**: one registry, one
  binder held and one dropped, a full GC proven to have run by a witness `WeakReference` rather than
  assumed from a bare `System.gc()` — the unheld gauge must read `NaN` and the held one its value.
  That test holds its own binder with `Reference.reachabilityFence`, because it never reads the local
  again and would otherwise be the defect it documents. Mutation-proven in the ordinary direction
  too: the scan was red on exactly the six sites before the fix and names file and line.
  Test and documentation only: no production code, REST, gRPC, proto, DTO, migration (**V58 stays
  free**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change.
- device-error-severity: `POST /api/v1/device/errors` stores the severity the client sends instead of
  stamping everything `ERROR` (issue #321, found working #300). `LogErrorRequestDto` has carried an
  optional `severity` since 016 — documented in its `@Schema`, in the client guide and in the
  response DTO — and both device POSTs called the `ErrorLoggingService` overload **without** it, the
  one whose whole body is `… , ErrorSeverity.ERROR)`. A client reporting `"severity":"WARNING"` was
  answered `"ERROR"` and the row carried `ERROR`, so the dashboard's Global Errors widget rendered
  every client-reported error at one level and its severity filter could not separate a disk-space
  warning from a fatal upload failure. The fix is that both endpoints pass
  `request.effectiveSeverity()`, which until now had **no production caller at all** — the method
  existed, and nothing reached it.
  **Two facts the ticket did not name and the tests had to establish.** `DeviceErrorController` is
  the only production caller of `ErrorLoggingService`, so the severity-less overloads are now
  reached by tests alone; they are deliberately left (deleting them is the #165 shape, a decision of
  its own) and recorded as **#326**. And the ERROR default is enforced **twice** — by
  `effectiveSeverity()` and again by `ErrorLog.create`, which maps a null severity to ERROR — so the
  two "no severity sent" tests stay green when the controller is put back to `severity()`, and that
  is written in their Javadoc rather than left as an implied claim. The boundary still calls
  `effectiveSeverity()`, so the default the request contract documents is the one applied where the
  request arrives.
  Tests assert both halves of the ticket's wording, because neither implies the other: the response
  body is built from the entity the service returned and would show the right value even if the
  column held another, while the column alone says nothing about what the client was told. The
  stored value is read as a **raw column** through `JdbcTemplate` after an explicit flush — the
  class is `@Transactional` and the entity carries an assigned UUID, so a JPA read would be served
  from the persistence context and return the very instance the controller built (#245's reasoning,
  one layer up). Mutation-proven in both directions: restoring the severity-less overload reddens
  the two sent-severity tests, and changing `effectiveSeverity()`'s default to `INFO` reddens the
  two default tests.
  **Documentation: not needed on the client side and that is the point** —
  `docs/postgres-delta-client-development-guide.md` already documents `severity?` with an ERROR
  default, so the guide described the intention and the code contradicted it. No REST **route**,
  gRPC, proto, DTO shape, migration (**V58 stays free**), `specs/NNN-*`, configuration-key, metric,
  cache, S3-key or frontend change.
- protobuf-4-35-from-bom: protobuf 3.25.9 → **4.35.1**, taken from the Spring Boot 4.1 BOM rather
  than declared (issue #304). #302 had held it at 3.25.9 through the BOM property so that the
  framework change and the transport change did not land together; gRPC had already moved to
  **1.83.1** on Boot 3.5 (#313), which is what Boot 4.1.1 sets, so what was left is protobuf alone.
  The Boot 4.1.1 BOM imports **both** families' BOMs — `protobuf-bom 4.35.1` and `grpc-bom 1.83.1` —
  so neither needs a version of its own here.
  **Removing the explicit version is what fixes the codegen, which is the opposite of what the
  previous comment predicted.** #302 recorded that Boot's version-less `protoc` and
  `protoc-gen-grpc-java` coordinates "resolve to no version (`Could not find
  com.google.protobuf:protoc:.`)" and pinned both in the `protobuf` block. That failure was a
  consequence of `protobuf-java` carrying a **direct** version, not of Boot's integration: a direct
  version sits outside dependency management, so there is nothing for the version-less coordinate to
  align to. With `protobuf-java` left to the BOM, both resolve, and the `protobuf` block shrinks to
  `plugins { create("grpc") }` — the codegen now follows the runtime artifacts instead of a second
  set of properties somebody has to keep in step. Pinning `protobuf-java` back to 3.25.9 pulls
  `protoc` down to 3.25.9 **with** it and the build stays green, which is that alignment observed
  rather than asserted.
  **A gencode/runtime mismatch cannot be shipped silently, and that is worth knowing before the next
  BOM bump.** Forced apart — `protoc` pinned at 4.35.1 against a 3.25.9 runtime — gencode 4.x calls
  `com.google.protobuf.RuntimeVersion.validateProtobufGencodeVersion`, which 3.25.9 does not have, so
  **`:compileJava`** fails with "cannot find symbol" across every generated message. It is a compile
  error, not a runtime one.
  **What the regenerated code actually is**, since "only the header moves" would be wrong: 4.35.1
  gencode extends `GeneratedMessage` instead of `GeneratedMessageV3`, carries
  `@com.google.protobuf.Generated` and the `RuntimeVersion` guard, and drops the builder overrides
  (`setField`, `clearField`, `setUnknownFields`, …) the 4.x base class now handles. None of it
  reaches our own code, which imports exactly two protobuf types — `ByteString` and `Timestamp`,
  both unchanged. `src/main/proto/delta-ingestion.proto` is untouched and its **diff is empty**.
  **Wire compatibility is measured, not inferred, and the gap in it is named.** A server built from
  this branch ran a real TCP session driven by **grpcurl** — a Go protobuf runtime, independent of
  our Java one exactly as the shipped C# client is: `GetSyncState` → `SubmitSchema` → a bidirectional
  `StreamChanges` (`SessionStart` `FULL_SNAPSHOT`, three `ChangeRecord`s covering `int_value`,
  `decimal_value`, `is_null` and a non-ASCII `string_value`, then `SessionEnd` with per-table
  reconciliation) → `SessionCommitted` naming a real segment key, with the watermark advancing 0 → 3.
  The changelog segment that session wrote — gzipped length-delimited protobuf produced by
  protobuf-java 4.35.1 — was then pulled out of S3 and **decoded record by record with protoc
  3.25.9**, so the durable journal already in production buckets stays readable by the old toolchain
  in both directions. **What was not done:** the shipped `dbf-data-extractor` itself was not run —
  this machine has neither a .NET toolchain nor the client's sources — so the DoD item asking for a
  session of that client stands open for both transport changes, this one and #313's, exactly as
  #313 left it.
  **`protoc` 4.35.1 for `osx-aarch_64` is a pure arm64 Mach-O** (3.25.9 was a universal binary), so
  the Apple Silicon property #313 exists for holds and improves; `protoc-gen-grpc-java` 1.83.1 stays
  the universal binary #313 measured.
  **Guards.** `GrpcArtifactVersionConsistencyTest` (#301) is green at 1.83.1 / 4.35.1 — one version
  per family on `runtimeClasspath`, with `grpc-protobuf`'s own declared `protobuf-java 3.25.9`
  resolved up to 4.35.1 rather than left beside it; mutation-proven by putting
  `protobuf-java-util 3.25.9` on the classpath, which reddens it. `./gradlew test -PexcludeIntegration`
  (2633 tests) and `./gradlew integrationTest` (307 tests) both green.
  The Gradle protobuf plugin moves 0.9.4 → **0.9.6**. No REST, gRPC contract, DTO, migration
  (**V58 stays free**), `specs/NNN-*`, configuration-key, metric, cache, S3-key or frontend change;
  no `docs/` page names a gRPC or protobuf version, so none needed rewriting.
- spring-boot-4-1: Spring Boot 3.5.16 → **4.1.1** — Framework 7.0.9, Security 7.1.1, Hibernate 7.4.5,
  Jackson 3.1.5, Flyway 12.4, Micrometer 1.17.1, JUnit 6.0.3, HikariCP 7.0.2, Testcontainers 2.0.5
  (issue #302, the atomic step of the migration, merged into `migration/spring-boot-4.1`; prepared by
  #299/#300/#301/#313). **Build**: technology starters (`-webmvc`, `-security-oauth2-resource-server`,
  `-flyway` — without it Boot 4 runs no migrations — and the per-technology test starters); caffeine,
  Testcontainers and Awaitility versions from the BOM; springdoc 3.1.1; `hypersistence-utils-hibernate-73`
  3.15.5; `spring-retry` and `annotations-api` gone. **protobuf held at 3.25.9** through the BOM property
  `protobuf-java.version` (Boot 4.1 manages 4.35.1; #304). **Boot's Gradle plugin now configures the
  protobuf plugin**: it adds a declared `grpc` plugin to every generate task itself, so our
  `generateProtoTasks` registration had to go ("a PluginOptions with that name already exists"), while
  its version-less `protoc`/`protoc-gen-grpc-java` resolved to no version, so both stay pinned.
  `spring-boot-properties-migrator` was read for `default`/`dev`/`prod`/`test` (positive control
  reported) — no renamed key — and removed.
  **Retry** is Spring Framework's `@Retryable(maxRetries = 2, delay = 1000, multiplier = 2.0)` +
  `@EnableResilientMethods`, pinned by behaviour in `AccountSyncServiceRetryTest` (three calls, 1 s then
  2 s apart; mutations: no enabler, `maxRetries = 1`), advisor order unchanged (`LOWEST_PRECEDENCE - 1`).
  **Jackson 3** in 10 main and 18 test files; `spring.jackson.use-jackson2-defaults: true` keeps the HTTP
  API — every #300 wire and acceptance test green **without a changed expectation** (#303 drops it).
  `JacksonConfiguration` is a `JsonMapperBuilderCustomizer`; `PluginDataValidator` keeps a Jackson 2 mapper
  of its own, json-schema-validator 1.5 being Jackson 2.
  **JSONB needed two library defaults set back**: `HypersistenceJsonMapperSupplier`
  (`hypersistence-utils.properties`) builds the mapper with Jackson 2 defaults — removing it reddens seven
  #300 JSONB characterizations — and `TableChangeStats` is `Serializable`, because hypersistence 3.15
  snapshots a JSON attribute by Java serialization and refuses anything else, which failed every load of a
  segment with stats. **Redis**: `GenericJacksonJsonRedisSerializer` with typing limited to
  `com.bitbi.dfm.*`/`java.*`, keys prefixed `jackson3:` so pods of both versions never read each other's
  entries during a rollout (mutation: dropping the prefix reddens four tests); two #300 expectations
  moved deliberately (the prefix; `BatchDetailDto` now round-trips), and the reads wait for the value,
  since Spring Data Redis 4 `Cache#put` can return before it is readable elsewhere. Both caches stay inert
  (#319). **Security 7** adds a `FACTOR_BEARER` authority to bearer tokens; nothing reads the set, and
  `TestSecurityConfigTest` pins `{ROLE_x, FACTOR_BEARER}`. **springdoc 3**: new `OpenApiDocsContractTest`;
  the document dumped on 3.5.16 and 4.1.1 has identical paths, operations and schema names, with more
  precise schemas only (nullable types, typed examples, Bean Validation constraints).
  Guard tests named by the ticket stayed green unchanged. `test -PexcludeIntegration` 2633/0 failed;
  `integrationTest` 307 tests, 14 skipped, 0 failed in `TZ=UTC` and `TZ=Asia/Jerusalem`. No REST route,
  gRPC, proto, DTO, migration (**V58 stays free**), `specs/NNN-*`, configuration-key, metric-name, S3-key
  or frontend change. See `docs/cr-spring-boot-4-1.md`.
- scratch-reserve-one-snapshot: The #193 scratch reserve stays at the frame plus **one** snapshot,
  and that is now a recorded decision rather than a gap (issue #296, raised by `review-architecture`
  as a MINOR on PR #295). The reserve is `max-frame-temp-bytes + max-temp-bytes` (deployed
  1.5 GiB + 1 GiB of the 5 GiB directory), while a streamed build holds the frame open beside up to
  `delta.checkpoint.snapshot-writers` (8) snapshot files — a gap that dates from #292 but mattered
  more after #293, which made the streamed shape every nightly incremental build instead of a
  site's one bootstrap. **Decided on measurement, not on the ceilings.** On the dev deployment,
  after a wipe and a `FULL_SNAPSHOT` of a ~5-million-record, 87-table site, the completed-batch
  Parquet of the same rows came to 95 MiB in total with a 15 MiB largest table, the day's
  `max_over_time(delta_parquet_scratch_bytes)` was 87 MiB and `delta.parquet.scratch.refused` was
  zero for every writer — so eight snapshots at once is about 120 MiB beside the frame, against a
  2.5 GiB reserve batch cannot touch. The on-disk size of the frame itself was not yet measured when
  this was decided; the first streamed build on that site is where it will be. **Rejected, with
  their costs:** reserving `frame + W x table` (9.5 GiB of a 5 GiB directory); reserving
  `frame + N x table` and capping the snapshot group at `N` (at `N = 2`, 45 passes over the local
  frame every night instead of 12 for 87 tables, paid whether or not the directory is busy);
  lowering `DELTA_CHECKPOINT_MAX_TEMP_BYTES` so the arithmetic fits (it trades a transient disk
  refusal for a deterministic per-table one that gives up after
  `delta.checkpoint.max-materialize-attempts` nights, #149); and retrying a scratch-refused
  snapshot group with one writer inside the same build — the right shape if refusals ever appear,
  not built because at these sizes it would never run, and not free, since the frame is already
  uploaded and part of the group may be published by then. **The operating rule** is written where
  an operator looks: `delta.parquet.scratch.refused{writer=checkpoint_table}` moving at all is the
  signal, one refusal costs a night (the next tick is the next cron occurrence), and the remedies
  are lowering `DELTA_CHECKPOINT_SNAPSHOT_WRITERS` first and then raising
  `DELTA_PARQUET_MAX_SCRATCH_BYTES` together with the volume's `sizeLimit`; the decision itself is
  to be revisited when the seven-day peak of `delta.parquet.scratch.bytes` passes about half the
  reserve. Stale wording that still called the streamed build "the bootstrap" is corrected in
  `ParquetScratchBudget`, `application.yml` and `k8s/base/configmap.yaml`, and a guide
  cross-reference that named a heading which no longer exists now names the real one.
  Documentation and comments only: no production behaviour, REST, gRPC, proto, DTO, migration
  (**V58 stays free**), `specs/NNN-*`, configuration-key, configuration-value, metric, S3-key or
  frontend change. See `docs/delta-client-v2-guide.md` ("Frame plus one snapshot is a decision,
  not an oversight").
- boot41-characterization-net: The JSON surfaces Spring Boot 4.1 moves — HTTP bodies, request
  acceptance, the seven JSONB columns and the Redis cache — are pinned on Boot 3.5 before the upgrade
  (issue #300, the safety net for #302 in `migration/spring-boot-4.1`). Tests only; every one was
  green on arrival, so each is backed by a named mutation listed in its PR.
  **What is pinned and where.** `contract/JsonResponseWireContractTest` holds whole bodies through
  new `contract/WireJson` (a template with `<uuid>`/`<instant>`/`<local-date-time>`/`<string>`
  placeholders and everything else literal), because `jsonPath` cannot see key order, an explicit
  `null` or `1` vs `1.0` — exactly what Jackson 3's `SORT_PROPERTIES_ALPHABETICALLY`, date handling
  and a `JacksonConfiguration` that Boot 4 no longer uses as the HTTP mapper can change: the Device
  API batch (a `null` `completedAt` written), error log (enum by name, `isRead`, free-form metadata
  numbers), `DeviceTokenErrorDto` (`error_description`, `NON_NULL`), authorize, refresh, the
  application `ErrorResponseDto` at 400/404 and the cursor page's `"nextCursor":null`. Bit BI's table
  and site lists and Parquet Export's listing (`producedAt`/`linkExpiresAt` as offset-less
  `LocalDateTime`) are pinned in their own contract classes, which already mock authentication.
  `contract/JsonRequestAcceptanceContractTest` pins acceptance: an unknown property and trailing
  content are ignored (201), an unreadable body and an unknown enum value reach the catch-all
  handler (500 with the generic body — no `HttpMessageNotReadableException` handler exists), and a
  scan of every registered `@RequestBody` type pins the **one** primitive in a request body,
  `ManualSqlGenerationRequestDto.forceFullGeneration` (owner and admin routes), whose `null` reads as
  `false` today and becomes an unreadable body under `FAIL_ON_NULL_FOR_PRIMITIVES`.
  `integration/JsonbColumnCharacterizationIntegrationTest` covers all seven `JsonBinaryType` mappings
  both ways — written through the repository and read back as `jsonb::text`, and a historical
  document set by raw SQL read back with its Java value types (`Integer`/`Long`/`Double`, `null`
  members, `ArrayList`/`LinkedHashMap`) — plus a guard that fails when a JSONB mapping is added
  unpinned. `integration/RedisCacheSerializationIntegrationTest` pins the cache.
  **Findings the pinning surfaced, recorded rather than fixed.** Bit BI's `TableListResponseDto` and
  `SiteListResponseDto` write an `"empty"` member from `isEmpty()`, and `ComparisonSummaryDto` a
  `changePercentage` from its getter — not record components, so their fate under Jackson 3 is a
  wire question. An `Instant` placed in a free-form JSONB map is stored as epoch seconds
  (`1768473000.123456000`), the plain-mapper `WRITE_DATES_AS_TIMESTAMPS` default hypersistence-utils
  builds, which Jackson 3 turns off — mixed forms would follow on one column.
  A `changelog_segments.stats` object with a member `TableChangeStats` does not declare fails the
  entity load, and a missing or `null` member reads as `0`. **Both Redis caches are inert in
  production**: `batch-details` declares
  `condition = "#result ..."`, which is evaluated before the call where `#result` is undefined, and
  `batch-first-page` is a self-invoked `protected` method; and the configured
  `GenericJackson2JsonRedisSerializer` cannot write `BatchDetailDto` at all (no JSR-310), so making
  either cache live — mutation-proven — turns the endpoint into a serialization failure. And
  `POST /api/v1/device/errors` drops the request's `severity` (always `ERROR`). Filed as #319 (the
  inert caches), #320 (an unreadable body answers 500) and #321 (the dropped `severity`); what bears
  on the upgrade itself is recorded on #302.
  **Time.** `TZ=Asia/Jerusalem ./gradlew integrationTest` on Boot 3.5 is the reference for #302:
  green on 2026-09-17 against Boot 3.5.16 — 88 classes, 306 tests, 14 skipped by `@Disabled` that
  predates this ticket, 0 failures. No production code, REST, gRPC, proto, DTO, migration (**V58
  stays free**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change.
- checkpoint-service-split: `CheckpointService` is split along its three roles, with no change in
  behaviour (issue #297, raised by `review-architecture` on PR #294 and again on PR #295). Two tickets
  running had moved **algorithms** out of the class (`BootstrapFrameWriter`, `ChangelogMerge`,
  `CheckpointFrameWriter`, `DecimalEnvelope`/`OpenTable`) and the file still grew to ~2300 lines,
  because the orchestration stayed. **What stays in `CheckpointService`** is what it is as an
  application service: choosing the build's path (fold, streamed bootstrap, merge; idle, refused,
  discarded — `run`, `runWithBudgetHeld`, `refuseRefold`, `build`) and the three orchestrators
  (`buildByMerge`, `buildFromSnapshotStream`, `materialize`) that own the **order** every advancing
  build follows. **`CheckpointFrameProducer`** produces the frame: the fold (`foldSite`,
  `BudgetedFold`, the frame written from it), the streamed bootstrap and the merge (`mergeIntoFrame`,
  `BudgetedMerge`), with the shared segment reader, fold-size report and frame-ceiling report.
  **`CheckpointSnapshotMaterializer`** writes the snapshots — the folded pass, the frame passes,
  writer groups, decimal envelopes — and keeps every `checkpoints` row (`prepareTable`,
  `publishTable`, `failTable`, `settleSiteWide`, `reapTablesAbsentFrom`, the idle probe's
  `hasRetryableUnmaterializedTables`). `CheckpointScratch`, `CheckpointShutdownCheck` and
  `SnapshotPass` are what they share. ~1030 lines stay in the service.
  **One boundary of the ticket's suggested set was not taken**: no single "give me frame(M) and a
  manifest" interface over the three producers. The fold hands back a heap state that the snapshots
  are written from one scratch file at a time, the frame uploaded and deleted first
  (`stillKeepsOneCheckpointScratchFileOnDiskAtATime`, #126/#153); forcing it into "a local file and
  a manifest" would change its scratch peak, which is behaviour, not structure.
  **Behaviour is held by construction and by test.** The bean, its constructor and every
  configuration key are unchanged — the collaborators are built inside the constructor, not injected
  — so `CheckpointServiceTest` (the ~100 cases over all three paths) runs **untouched**. Every moved
  log line keeps its text **and its logger category**: the collaborators log under
  `CheckpointService`, which is what an operator sets to DEBUG to size the fold and what three tests
  attach `LogCapture` to. The public exception types stay nested in `CheckpointService`;
  `BuildEndedByShutdownException` goes from private to package-private only so the collaborators
  can raise it. **The invariant the ticket asked to pin**: the epoch checked before the first object
  is in the bucket (#136/#142), the frame before any snapshot (#153), then the pointer and its event —
  asserted before this change only on the default fixture's streamed bootstrap. New
  `checksTheEpochThenWritesTheFrameThenTheSnapshotsThenThePointerOnEveryPath` holds it on the fold,
  the streamed bootstrap and the merge; mutation-proven before and after the split (the epoch check
  moved after the merge path's frame upload, and the fold path's snapshots moved ahead of its frame,
  are each caught by that test **alone**). One test changed: `ParquetScratchOrphanSweeperTest`'s
  textual prefix guard reads `CheckpointScratch.java`, where scratch files are now created.
  **Found on the way and fixed in the same PR**: `IssueFindScriptTest` (#308) inherited `GIT_DIR`
  and `GIT_INDEX_FILE` when run from the pre-commit hook, so its fixture `git init` reinitialized the
  **real** repository and set `core.bare=true` in its shared config — every checkout and worktree
  then refused `git add` — while the test stayed green by hand; its subprocesses now drop every
  `GIT_*` variable. No REST, gRPC, proto, DTO, migration (**V58 stays free**), `specs/NNN-*`,
  configuration-key, metric, S3-key, log-message or frontend change.
- boot-3-5-16-deprecations: Spring Boot 3.5.6 → **3.5.16** (Framework 6.2.19, Security 6.5.11,
  Jackson 2.21.4) and JaCoCo 0.8.13 → **0.8.14**, the first release that supports Java 25 officially,
  with the deprecated calls Boot 4 removes taken out first (issue #299, the first ticket of the Spring
  Boot 4.1 migration, merged into `migration/spring-boot-4.1`). Boot 4's own migration guide starts
  from the latest 3.5.x with no deprecated API in use, since everything deprecated in 3.x is gone in
  4.0. Compiled with `-Xlint:deprecation,removal`, the Spring, Spring Security, Testcontainers and
  swagger-annotations warnings are now **zero**: `AuthorizationManager#check` → `authorize` in
  `MetricsScrapeAccessTest`/`MetricsScrapeBindingTest`; the Testcontainers 2 container classes
  (`org.testcontainers.postgresql.PostgreSQLContainer`, no longer generic, and
  `org.testcontainers.localstack.LocalStackContainer`, whose single edge endpoint `getEndpoint()`
  replaces `getEndpointOverride(S3)` and whose services are named by string) in
  `TestContainersManager`/`AbstractIntegrationTest`; and `@Schema(required = true)` →
  `requiredMode = REQUIRED` in `BatchHistoryController` and `CreateComparisonRequestDto` — the
  deprecated attribute is `Schema#required` only, `@Parameter(required = …)` is not deprecated and is
  untouched. **Proven by comparison, not asserted**: the OpenAPI document (`/api-docs`, which is where
  springdoc serves it outside the `dev` profile) was dumped before and after and is identical after
  key sorting, all 180 `required` entries included.
  **`ActuatorConfiguration` is deleted.** It hand-declared `WebMvcEndpointHandlerMapping` — a
  springfox-era workaround — which Boot's `WebMvcEndpointManagementContextConfiguration` declares
  `@ConditionalOnMissingBean` with the same links-mapping rule, so the manual bean only shadowed it;
  in Boot 4 the class also moves to `org.springframework.boot.webmvc.actuate.endpoint.web`. The
  status and content type of `/actuator`, `/actuator/health`, `/health/liveness`, `/health/readiness`,
  `/actuator/info`, `/actuator/prometheus`, `/actuator/metrics` and `/actuator/env` were recorded
  before and after and did not change, `MetricsScrapeContractTest` stays green, and
  `ActuatorHealthContractTest` gains `/actuator/info` so it is held on the fast gate rather than only
  by `Auth0JwtValidationIntegrationTest` (mutation: dropping `info` from the exposure list reddens
  it). The dead `management.metrics.export.prometheus.enabled` key is removed — it was renamed in
  Boot 3.0 and bound to nothing.
  **One new Spring deprecation arrived with the bump and is fixed rather than carried**: Framework
  6.2.x marks `ContentCachingRequestWrapper(HttpServletRequest)` for removal, because an unbounded
  cache holds the whole request body in heap. `PluginAuditFilter` passes a limit of **1 MiB + 1 B** —
  one byte past its own hashing limit, so an oversized body still reads as oversized instead of being
  cached truncated and hashed as if it fitted, while the controller still receives the body whole.
  The one observable change: for a body above 1 MiB, `plugin_audit_logs.request_body_size` records
  the cached 1 048 577 rather than the full length (the hash stays `BODY_TOO_LARGE`). The filter had
  no test; `PluginAuditFilterRequestBodyTest` now pins both sides, and bounding the cache at exactly
  the hashing limit (the mutation) reddens the oversized case. **Left, deliberately**: Jackson 2.21's
  `ObjectMapper#setSerializationInclusion` deprecation in `JacksonConfiguration` — not a Spring API,
  and #302 rewrites that class for Jackson 3 — and the non-Boot deprecations the ticket lists as out of
  scope (bucket4j `Refill`, commons-csv, POI, commons-compress, the project's own `@Deprecated`).
  No REST, gRPC, proto, DTO, migration (**V58 stays free**), `specs/NNN-*`, metric, S3-key or frontend
  change; configuration loses one dead key.
- issue-find-path-roles: `scripts/issue-find.sh` no longer goes silently empty on a correctly escaped
  path, and has a test (issue #308, found working #298). Its path argument plays three roles that want
  different spellings, and the script used one spelling for all of them: a **regular expression** over
  issue bodies (where `.` must be escaped), a **literal** interpolated into the `--jq` string of the PR
  section, and a **git pathspec**. So `ci-cd\.yml` made jq refuse the expression (`"\."` is an invalid
  escape in a string literal) and matched no file as a pathspec, leaving two of the three path sections
  empty with nothing to tell "found nothing" from "could not search" — on the search `/task` makes
  mandatory before taking a ticket and before filing one. Now the argument is used as given only for
  `test()`; its literal form (the escapes removed) goes to `gh pr list --search`, reaches jq only through
  `--arg`, and becomes the pathspec `:(icase)*<literal>*` — the fnmatch `*` crosses directories, so a
  bare file or class name finds `.github/workflows/ci-cd.yml` rather than needing the full path. A
  failing `git log` (no `origin/develop`, say) now prints that it failed instead of `2>/dev/null`
  hiding it, and a failed PR search says so rather than `|| true`. **Tests**: `IssueFindScriptTest`
  runs the script in a throwaway git repository whose `origin/develop` is a local ref, against a
  stand-in `gh` (`src/test/resources/process/fake-gh-issue-find`) that applies `--jq` with a real jq
  and returns its failure as gh does — six scenarios, no network. Mutation: putting `$p` back into the
  `--jq` string fails the escaped-path scenario. That mutation first **passed**, because the script was
  not a declared input of `test` and the task stayed UP-TO-DATE — the #298 trap for the third time — so
  `scripts/issue-find.sh` is an input of `test` now, and the pre-commit hook runs
  `com.bitbi.dfm.documentation.*` when it changes. No production code, REST, gRPC, proto, DTO,
  migration (**V58 stays free**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change.
- grpc-classpath-single-version: Every `io.grpc:*` artifact on the runtime classpath is one version,
  and so is every `com.google.protobuf:protobuf-java*` artifact — held by a fast-gate test instead of
  by luck (issue #301, a guard for the Spring Boot 4.1 migration, landed in
  `migration/spring-boot-4.1`). Boot 3.5 manages neither family; Boot 4.1 manages both (`grpc-bom`
  1.83.1, `protobuf-bom` 4.35.1, through Spring gRPC), and `io.spring.dependency-management` lets an
  explicit version win only on a **direct** dependency, so `grpc-api`/`grpc-core`/`grpc-util`/
  `grpc-protobuf-lite` follow the BOM while `build.gradle.kts`'s direct declarations keep theirs.
  Compilation passes on such a mix; the failure arrives at run time inside the Delta ingestion server
  on :9090, which nothing else in the suite would notice first. `GrpcArtifactVersionConsistencyTest`
  (`src/test/java/com/bitbi/dfm/config/`, no Spring context) scans the class loader's
  `META-INF/MANIFEST.MF` resources and fails naming every member of a diverging family with its
  version. **Where the version comes from was measured, not assumed**: neither gRPC 1.83.1 nor
  protobuf 3.25.9 ships `pom.properties`, so the artifact name is the jar's file name and the version
  its manifest (`Implementation-Version` for gRPC, `Bundle-Version` for protobuf; `pom.properties` is
  preferred when a jar has its own). Membership also requires the family's package inside the jar,
  so `com.google.api.grpc:*` (`grpc-google-*`, its own version line) is not read as gRPC, and a member
  with no version in its metadata is a divergence rather than a skip. Two fail-closed properties: the
  scan must find `grpc-api`, `grpc-core`, `grpc-stub`, `grpc-protobuf`, `grpc-netty-shaded` and
  `protobuf-java`, so a blind scan cannot read as a consistent classpath; and the reader
  (`GrpcArtifactVersions`) is pinned over synthetic jars in `GrpcArtifactVersionsTest`.
  Mutation-proven: `runtimeOnly("io.grpc:grpc-util") { version { strictly("1.82.0") } }` turns the
  guard red naming `grpc-util 1.82.0` beside seven 1.83.1 artifacts. Pinning the family on Boot 4.1
  is #302; the protobuf 4 upgrade is #304. Test and documentation only: no production code,
  `build.gradle.kts`, REST, gRPC, proto, DTO, migration (**V58 stays free**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change.
- grpc-1-83-native-codegen: gRPC 1.68.1 → **1.83.1** and protobuf 3.25.5 → **3.25.9** (`protoc` and
  `protobuf-java`, one property), still on Spring Boot 3.5 (issue #313). The reason is the build, not
  the runtime: `protoc-gen-grpc-java` for `osx-aarch_64` is an **x86_64** Mach-O up to 1.75.0 and a
  universal binary from 1.76.0, and macOS 27 has no Rosetta, so `:generateProto` — and with it the
  per-task gate and the pre-commit hook — failed in every **fresh** worktree ("program not found or is
  not executable"); older checkouts passed only because the task was UP-TO-DATE. The per-worktree
  workaround used in #298/#311 (copied generated sources, `generateProto` disabled in a temporary
  `GRADLE_USER_HOME`) is retired. **Transport moves separately from the framework**, the migration's
  own rule, only earlier: 1.83.1 is what the Spring Boot 4.1.1 BOM sets, so #302 now pins protobuf
  3.25.9 alone and #304 narrows to protobuf 3.25 → 4.35. No protobuf 4 here — `grpc-protobuf` 1.83.1
  depends on `protobuf-java` 3.25.x; `runtimeClasspath` resolves every `io.grpc:*` to 1.83.1 and
  `protobuf-java` to a single 3.25.9 (the explicit 3.25.5 had been holding it below what gRPC asks
  for). **Rejected**: running the x86_64 1.68.1 plugin through Docker — it works and its output is
  byte-identical, but it is a temporary override in `build.gradle.kts` that #304 would delete, while
  1.83.1 fixes the build for good. `delta-ingestion.proto` is untouched; the regenerated message
  classes differ only in their `Protobuf Java Version` header, and the service stub drops
  `@javax.annotation.Generated` and gains `newBlockingV2Stub`/`DeltaIngestionBlockingV2Stub` (unused).
  Wire compatibility with the shipped Windows client is checked by a real session against a build of
  the branch, not inferred. No REST, gRPC contract, DTO, migration (**V58 stays free**),
  configuration-key, metric, S3-key or frontend change.
- graphql-budget: `scripts/board.sh` moves a card for 3 GraphQL points instead of ~500 (issue #311).
  The GraphQL limit is 5000 points an hour per account, shared by every session, subagent and
  script. Measured: `gh project item-list --limit 500` ~200, `field-list` ~100, `item-list --limit
  100` ~40, `gh pr checks`/`issue view` ~1 — and the old `board.sh status` used two `item-list 500`
  and a `field-list` per transition. It now reaches GitHub only through `gh api`: one 1-point query
  for the card and the `Status` field resolved by name (no copy of "Board identifiers"), direct
  mutations, a one-card re-read, and REST for labels, issue state and `show`. New `board.sh list
  <column>…` reads the board at 1 point per 100 cards. `/github-issue`, `/merge` and the dispatcher
  use `board.sh` instead of `item-list`/`field-list`/`item-edit`, and CI is polled `--interval 60`.
  `CLAUDE.md` gains a "GraphQL budget" subsection with the table and rules. `BoardScriptTest` runs
  the script against a stand-in `gh` that refuses anything but `gh api` (mutation: `item-list` back
  in the lookup fails five scenarios); the script is a declared `test` input and a pre-commit
  trigger. No production code, REST, gRPC, proto, DTO, migration (**V58 stays free**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change.
- migration-base-branch: A ticket can land somewhere other than `develop` (issue #298). The Spring
  Boot 4.1 migration runs in `migration/spring-boot-4.1` (#299–#304 merge into it, #305 lands it),
  and three gaps would have stopped that chain: `Closes #N` fires only on the default branch, so a
  ticket merged into the branch stayed open and `board.sh unblock` freed nothing; `ci-cd.yml` ran
  no checks on PRs into it; and the commands hardcoded `develop`. A migration ticket now declares
  `` Base branch: `migration/<name>` `` at the top of its body; new `scripts/issue-base.sh` is the
  one reading of it (column 0, exact form, before the first ATX heading, outside code) and refuses a
  malformed or second declaration or any other branch with exit 2 — every command stops on that
  instead of assuming `develop`, and resolves the base before taking the ticket. `/task` and
  `/github-issue` branch, sync and open the PR against the base; `/merge` reads `baseRefName`,
  requires it to match the ticket's, closes the issue explicitly when the base is not `develop`
  (single-quoted comment — double quotes would execute the backticks), then runs `unblock`, and does
  not squash a PR whose head is the migration branch. `ci-cd.yml` triggers on `migration/**` for push
  and pull_request (`run_full_pipeline` stays false). Flyway numbers are one namespace across both
  branches. Rejected: base in prose only, and migration tickets straight into `develop`.
  `IssueBaseBranchScriptTest` (29 cases, #298's real body among them) is mutation-proven, and the
  script is a declared `test` input plus a pre-commit trigger, since the first mutation run showed
  the test was otherwise never re-run. Branch protection on `migration/**` is a human's setting. No
  production code, REST, gRPC, proto, DTO, migration (**V58 stays free**), `specs/NNN-*`,
  configuration-key, metric, S3-key or frontend change.
- review-command-issue-templates: `/review [pr#] [issue#] [--comment]` runs `/task`'s three review lenses on their own and reports one table (verdict, SERIOUS in full, MINOR by count) — no fixes, no merge, no board move. It fills the "`review` skill" that `CLAUDE.md`, `/github-issue` step 8 and `/merge` named for later review rounds and that did not exist. A lens without a `VERDICT:` line is *no verdict*, never READY; READY covers the lenses only, not CI, review threads or Conductor diff comments; `--comment` posts the table as one PR comment. Issue forms in `.github/ISSUE_TEMPLATE/` (`task`, `bug`, `decision`; blank issues off) carry the follow-up rule's three lines as fields and add the card to project 16; `gh issue create --body` gets no form, so an agent writes the same sections by hand. `scripts/board.sh` never set a `status:*` label from #277 on — `strip_status_labels` read into a non-`local` `label` and emptied `set_status`'s — so `board.sh unblock`, which selects by `status: blocked`, never unblocked anything; one `local` fixes it (found filing the Spring Boot 4.1 migration tickets #298–#305). No production code, REST, gRPC, proto, DTO, migration, configuration-key, metric, S3-key or frontend change.
- delta-in-heap-site-streamed: An incremental checkpoint build holds the period's changes in heap
  and streams the site past them, so `delta.checkpoint.max-fold-bytes` bounds a night's work rather
  than the site (issue #293, the ceiling #292 left standing for every build after the first). The
  fold seeded itself from the reload frame — the site's **whole state** — so the ceiling was a
  ceiling on the site, permanently: a site that outgrew it was refused every night thereafter and
  never shrank back. Since #290 the arithmetic is ~2216 bytes for a 20-column row, so the shipped
  1.2 GiB budget holds ~545k rows and `fyt-new` (4 992 131 rows, ~11 GiB) is out of reach of any
  constant factor.
  **The two sides are inverted, and nothing else moves.** `ChangelogMerge` folds the segments above
  the pointer and joins the streamed frame against them record by record — absent from the delta,
  emit unchanged; deleted, emit nothing; replaced by an `INSERT`, emit the delta's row whole; patched
  by `UPDATE`s alone, emit the frame's row with those columns overwritten — then `drain` emits the
  rows the frame never had. The new frame is written to local scratch and the snapshots are written
  from **that file**, which is #292's `writeSnapshotsFromFrame` verbatim, parameterized by
  `SnapshotPass`; `CheckpointFrameWriter` is the frame file and manifest both producers now share,
  leaving `BootstrapFrameWriter` only its all-`INSERT` contract check.
  **The idle visit is the same shape with an empty delta, and that is where a second ceiling went.**
  A nightly rematerialize of a missing table (#128/#137/#149) and a forced `rebuildFromFrame` folded
  the whole site purely to re-emit it, so the budget applied to a build with **no changes at all**;
  now they stream, fold nothing, upload no frame and leave the pointer alone. A build with **no seed
  frame** is deliberately untouched — there is nothing to stream against, so a bootstrap that is not
  one whole `FULL_SNAPSHOT` session still folds its own records (and #292 still handles the one that
  is).
  **What "identical" means is stated rather than assumed, and asserted against the code being
  replaced.** `ChangelogMergeEquivalenceTest` compares the merged frame with
  `CheckpointFrame.records(ChangelogFold.fold(...))` over scripted and generated histories — all
  three operations, degraded and exotic values (`NaN`, `±Infinity`, bytes, NULL) included — table by
  table and in order, and separately requires the two frames to re-fold to the same state. The rows,
  their values and the per-table order are the fold's; what differs is the interleaving *between*
  tables, since rows the frame never had are appended after it rather than inside their own table's
  block — the statement #292 already makes about the bootstrap frame, and for the same reason:
  nothing reads a frame's record order (a snapshot is written against the declared schema, a re-fold
  looks columns up by name). Column order **within** a record follows the source record rather than
  the table's first-seen layout, which for a table whose rows carry the same columns is the same
  order.
  **Two rules exist only to keep that equality exact and are worth naming, because both are
  invisible until a test compares the two paths.** A row the delta deleted and then created again
  is emitted at the **end** of its table, not where the frame had it, because a fold removes and
  re-appends it (`recreated`). And an `UPDATE` with no prior `INSERT` keeps **only the columns it
  names** — new `ChangelogFold.applyPatch`, the existing-row branch with no row — so the merge can
  tell "these columns changed" from "this is the whole row"; `apply` seeds such a row with its key
  columns, which is right when there is no base and wrong when there is one. The classification
  lives in two sets beside the fold (`patched`, `tombstoned`) rather than as a field on `FoldedRow`,
  whose per-row footprint #290 had just spent a ticket shrinking; both are bounded by the delta and
  both are charged to the same byte budget, so the key means one thing on both paths.
  **The fallback is hash partitioning, taken before anything is written.** A delta outgrows the
  budget when builds have not run for weeks, or when the client streams a very large incremental
  session — the answer to this ticket's prerequisite question is that `dbf-data-extractor` opens
  `CONTINUOUS` for an **incremental** change set of a million records (`SelectMode`,
  `ContinuousThreshold`), and that its steady state is `DELTA` rather than periodic `FULL_SNAPSHOT`,
  which is what made this ticket worth doing for DBF sites and not only for CDC ones. On
  `FoldTooLargeException` the merge re-runs in K partitions of `identityHash64(identity)` applied to
  **both** sides, K starting at 1 and multiplying by 4 up to `delta.checkpoint.max-merge-partitions`
  (64). The refusal happens while the delta is being folded, so nothing durable exists: the frame is
  a local scratch file that has not been uploaded, which is what makes the retry safe — the same
  property #292 leans on. Counted **once per build** on new `delta.checkpoint.builds.partitioned`
  (registered at zero) with a WARN naming K, and deliberately **not** a value on
  `delta.checkpoint.builds.aborted`, whose contract is refusals that never repair themselves: this
  build succeeds. Past the ceiling it ends on `builds.aborted{reason=fold_too_large}` exactly as
  before. The cost is stated rather than hidden: every partition re-reads the frame and every
  segment, so K passes do K times the I/O, and the rows of one table come out partition by partition
  rather than in the fold's order.
  **`delta.checkpoint.fold.bytes` keeps its name and changes what it samples — a decision, not a
  side effect.** It is still "the peak heap this build held as folded rows against the key that
  bounds it", which is what an alert on it means; on the merge path that is the delta, and on a
  build with no seed frame it is still the site. Renaming it would have moved every dashboard
  reading it to say the same thing in another unit.
  **Measured rather than promised** (the DoD's last item): a 500 000-row site with a 5 000-row delta,
  same records both ways — fold 286–397 ms holding 0.5–0.9 GB, merge 57–93 ms holding **1.7 MB**. Not
  slower, about four times faster, and three orders of magnitude less heap.
  New keys `delta.checkpoint.streaming-merge` (the rollback, as `streaming-bootstrap` is) and
  `delta.checkpoint.max-merge-partitions` (refused below 1 by name, #251's rule). No REST, gRPC,
  proto, DTO, migration (**V58 stays free**), `specs/NNN-*`, existing configuration-key, existing
  metric-**name**, S3-key or frontend change. `CheckpointService.buildCheckpoint` now returns an
  empty map for a successful incremental build as well as for a streamed bootstrap — production
  callers ignore it, and the tests that read it were rewritten to read the artifact instead. See
  `docs/delta-client-v2-guide.md` ("The delta is in heap, the site is on the wire").
- bootstrap-streams-full-snapshot: A site's first checkpoint is built without folding the site into
  heap, because for that build there is nothing to fold (issue #292). `delta-ingestion.proto`
  declares `FULL_SNAPSHOT = 1; // bootstrap or re-baseline; all records are INSERTs` — a guarantee of
  the wire contract, not an observation — so a snapshot of the source repeats no key and the fold is
  the identity map: every record already **is** the row that survives, and a checkpoint frame is by
  definition an all-`INSERT` changelog. The general path nevertheless built a hash map of every row
  in the site to detect collapses the contract says cannot happen, and since #152 that map is the one
  full-site copy left in heap — so a bootstrap large enough was refused `fold_too_large` for a fold it
  never needed, permanently: pointer at zero, retention frozen, no snapshots, `wipe_pending` never
  cleared. Two production sites sat in that state; #290's ×2.1 rescued the smaller one and leaves
  `fyt-new` (4 992 131 rows, 86 tables, ~11 GiB of fold against a 1.2 GB budget) exactly where it was,
  which is what this ticket is for.
  **The shape.** A build with **no seed frame** whose whole history is `FULL_SNAPSHOT` segments
  streams them straight into the reload frame on local disk (`BootstrapFrameWriter`) and then writes
  each table's Parquet by re-reading that **local** file — one pass closing the decimal envelopes of
  every table that declares one, then `ceil(tables / W)` passes writing `W` tables at once, where
  `W = delta.checkpoint.snapshot-writers` (new key, default 8, `< 1` refused at startup naming the
  value, the #185/#251 rule). Passes are `1 + ceil(tables / W)` — **12** for 86 tables at W=8 — and
  that number is a function of the table count and W alone, never of the row count, which is the
  whole property. Heap is one record, `W` row-group buffers (8 × 16 MiB) and the repeated-key hash
  set, the only term that grows with rows and at eight bytes each (~80 MB for five million).
  **Measured rather than estimated, as the DoD asks**: `CheckpointBootstrapStreamingIntegrationTest`
  builds a synthetic 40-table × 250-row site and the build logs `10000 record(s) across 40 table(s),
  6 pass(es) over the local frame with 8 snapshot writer(s), no fold`, with
  `delta.checkpoint.max-fold-bytes` pinned at **65 536 B**; the identical fixture with the flag off is
  refused at an estimated **65 778 B** with `fold_too_large` before consuming a fraction of the
  records. The two together are the mutation as well as the measurement.
  **Why W is a trade and not a free parameter, which is the open design question the ticket posed.**
  One writer per table would put `86 × delta.parquet.row-group-bytes` ≈ 1.3 GiB of buffer on the heap
  — the ceiling this path removes, arriving from the other direction — while W=1 costs one pass over
  the whole local frame per table. The bounded-W answer costs `W ×` buffer and a pass count that does
  not grow with the site. **One consequence is stated rather than hidden**: unlike the folded path,
  this one holds the frame open **across** the snapshot passes, because they read it, so its scratch
  peak is `frame + W × table` rather than one file at a time. Charged as bytes are written, not at the
  ceilings; a directory with no room ends the build and the next tick retries.
  **The contract guard, and where it fails safe.** A record that is not an `INSERT`, or a key already
  seen in its table, is the one input on which the two paths would *disagree* — the fold collapses
  the pair into one row, this path would emit two rows sharing a key. It is refused, logged naming
  the site, and the build falls back to the general fold, which is correct whatever the data does;
  nothing has been uploaded, because the frame is local until the guard has passed. The guard is a
  set of 64-bit FNV-1a hashes of `ChangelogFold.identityOf` — the fold's own identity function, so
  the two paths agree on what "the same row" is — and a hash collision reads as a repeat and does the
  same harmless thing (~10⁻⁶ at five million keys). `delta.checkpoint.streaming-bootstrap` (new key,
  default **true**) is the rollback without a code deploy, not the safety.
  **The frame it writes is the frame the fold would have written, as a set of records** — not
  byte-for-byte, and the difference is deliberate: the fold groups rows by table so `CheckpointFrame`
  emits table by table, while this writer emits them interleaved as they arrive and renumbers the
  frame-local `seq`, neither of which survives a re-fold. The relative order *within* a table is
  identical, since the fold keeps rows in insertion order, so each table's snapshot rows come out in
  the same order too. Pinned by `BootstrapFrameWriterTest` against a real fold of the same input and
  by `CheckpointServiceTest.theStreamedFrameCarriesTheRecordsTheFoldWouldHaveEmitted`.
  **Snapshots are identical because they go through the same renderer, not a second one.**
  `writeParquet` was split into the two pieces it is composed of — an incremental `DecimalEnvelope`
  and an `OpenTable` fed row by row — and `writeParquet` is now their composition, so schema mapping,
  coercion and the degradation tally of #215/#237/#240 are literally shared;
  `anOpenTableFedRowByRowProducesTheSameFileAsWriteParquet` requires the two forms to produce the
  **same bytes**. The per-table `checkpoints` bookkeeping was extracted the same way
  (`prepareTable`/`publishTable`/`failTable`), so the retry cap (#149), the no-schema hole, the
  scratch-refusal-ends-the-build rule (#150) and the shutdown classification (#162) are one
  implementation for both paths.
  **The strongest statement about equivalence is not a test that was written for it**: this class's
  default unit fixture is a bootstrap `FULL_SNAPSHOT`, so ~90 of `CheckpointServiceTest`'s cases now
  run through the streamed path unchanged, and the whole integration suite is green. Six tests were
  re-pinned rather than weakened, each because its subject really is the fold or the folded path's
  one-file-at-a-time scratch invariant, and the streaming path's own counterparts were added beside
  them.
  **One contract moved and is documented**: `buildCheckpoint` returns an empty map for a successful
  streamed build, since there is no fold to return. Production callers ignore the value; five
  re-baseline integration assertions that read it now fold the **published frame** instead, which is
  the better subject anyway — it is what the next build seeds from.
  **Review round 1 found the one thing this path changed underneath a neighbouring budget, and two
  reviewers found it independently.** The #193 scratch reserve is `delta.checkpoint.max-frame-temp-bytes`
  and its justification is a sentence this ticket falsified: "the declared size of the largest scratch
  file the checkpoint path holds, and it holds only one at a time (#178)". The streamed path's snapshot
  passes *read* the frame, so it stays on the volume beside the table files, and batch writers were
  still being held back by a reserve sized for a path that no longer exists. The reserve is now
  `max-frame-temp-bytes + max-temp-bytes` — the frame **and one snapshot** — deployed 1.5 GiB + 1 GiB
  of the 5 GiB directory, leaving batch a 2.5 GiB share that still clears its own 1 GiB ceiling, and
  `ParquetScratchCeilingBudgetTest` asserts both (mutation-proven: lower the deployed directory budget
  and it names the frame, the snapshot and their sum). **That corrects the `checkpoint-scratch-reserve`
  entry below**, which records the arithmetic #193 shipped — "5 GiB directory, 1.5 GiB frame, 3.5 GiB
  batch share" — and whose batch share is 2.5 GiB from this ticket onwards; the stale copies of it in
  `k8s/base/configmap.yaml` and in the guide's own #193 paragraph were found by review round 1 and
  rewritten rather than left to contradict the paragraph three screens above them.
  **The reviewers' stronger form —
  `frame + W x table <= budget` — was declined with its arithmetic, not waved off**: it demands
  9.5 GiB of a 6 GiB volume at the shipped W=8, and it is a rule this repository does not apply to the
  batch side either, where the guard asserts `batchShare >= batchCeiling` rather than
  `max-concurrent x batchCeiling`. The per-file keys are safety ceilings, not size estimates — the
  deployed ones are gigabytes against artifacts in the low hundreds of MiB — and the directory is
  charged by bytes *actually written*, which is exactly the trade #150 settled when it chose
  incremental charging over reserving at the ceiling; reserving at the ceilings would refuse writers
  that fit many times over. So what the arithmetic guarantees is **progress** (frame + one snapshot,
  always), the writers after the first take whatever is free, and a refusal is the ordinary transient
  ending with the next tick retrying. The reciprocal is written down rather than left implicit: with
  `W > 1` the checkpoint path can hold more of the shared directory at once, so a completed-batch
  artifact may spend extra backoff attempts while a large first checkpoint builds.
  No REST, gRPC, proto, DTO, migration (**V58 stays free**), `specs/NNN-*`, metric-name, S3-key or
  frontend change; two new configuration keys, both with the shipped behaviour as their default.
  See `docs/delta-client-v2-guide.md` ("The first bound is heap", "Sizing note").
- fold-row-footprint: A folded row carries its column names once per table instead of once per row,
  and its key once instead of twice (issue #290). The fold is the checkpoint build's real ceiling
  (#152) — the one full-site copy left in heap, everything around it already streaming (#112, #126)
  — so the row's *representation* is the ceiling multiplied by whatever redundancy it carries, and
  it carried three kinds. Every row held its own `LinkedHashMap` of column **names**, and protobuf
  mints a fresh `String` per record, so five million rows retained five million copies of the same
  twenty names at a map entry plus a string header each. The **key columns** were held twice, in
  `key` and again in `data` — a duplication the UPDATE branch already treated as given ("an existing
  row already carries its key columns in data from the original INSERT"). And the **identity**
  string is a third copy of the key. The first two are gone: a table owns one canonical set of names
  (`FoldedTable`, an append-only layout) and a row is a `Value[]` aligned with it — one reference per
  column instead of an entry and a name — with `key()` and `data()` as read-only views that retain
  nothing, so `CheckpointFrame` and the snapshot writers are unchanged. The key is read back out of
  the values by the table's key column names, and the row whose key column never appears in its data
  (a client may send it in `key` only — `foldsARowWhoseDecimalKeyIsNonFinite` is exactly that shape)
  keeps a small side array for those columns alone, `null` otherwise. **The identity string is
  deliberately not shortened to a hash**, which the ticket named as the third candidate: a collision
  folds two distinct rows into one, i.e. silent data loss, and verifying the full key on a hit means
  keeping the full key anyway.
  **Measured rather than argued, because the estimate is what the ceiling is enforced against.**
  `ChangelogFoldFootprintTest` folds a synthetic wide site and compares the new estimate against the
  pre-#290 formula written out verbatim beside it, so the saving is stated by the test rather than by
  a comment that goes stale: a twenty-column row with eight-character string values goes
  **4747 → 2216 bytes, a factor of 2.1**, and the factor is ~3.5 on narrow numeric rows, where the
  names were most of the weight. Against the observed production budget (1 207 959 552 B, half of
  `-Xmx` 2.25 GiB) that moves the ceiling from ~254 k such rows to ~545 k. **The honest answer to the
  ticket's last question is therefore split**: `demo site iii` (439 693 applied) now fits where it
  did not, and `fyt-new` (4 992 131) still does **not** — it needs roughly 11 GiB of fold and no
  constant factor reaches it. Removing the ceiling means spilling the fold to disk with an external
  sort, deferred at #152 and still deferred; raising the pod's heap or setting
  `DELTA_CHECKPOINT_MAX_FOLD_BYTES` explicitly is the operational answer in the meantime.
  **The estimate is recalculated, not left to drift**, which is the half that would otherwise make the
  budget and `delta.checkpoint.fold.bytes` lie in the other direction: a row is now its header, its
  identity string, one array slot per column it spans and its values, while the column **names** are
  charged once to the table (`sharedEstimatedRetainedBytes`) on the record that introduces them —
  and never refunded, because a name outlives every row that used it. That is the one behavioural
  change in the accounting and it is what three `ChangelogFoldTest` size assertions had to be
  restated for (`applyChargesAnInsertAndRefundsItsDelete`, `applyNetsToZeroAcrossInsertUpdateAndDelete`,
  `applyChargesAnUpdateOfARowItHasNotSeen` now warm the table first, so each measures the row alone —
  expectations about *sizes*, not about data). `CheckpointServiceTest`'s 75 % WARN fixture derives its
  budget from the peak rather than from a row-count proportion for the same reason.
  Folding semantics are untouched and pinned by the unchanged data assertions: INSERT replaces,
  UPDATE merges, DELETE removes, an absent row's UPDATE still materialises its key columns, and
  `everySpellingValueMapperCallsNonFiniteFoldsUnderItsCanonicalIdentity` /
  `CheckpointFrameTest`'s round trip pass with no change to what they expect. `theRunningTotalAgreesWithAWalkOverTheFold` pins that the running total the ceiling uses equals a walk over the fold, so
  the two cannot drift apart. Mutation: charging the column name per row instead of per table
  (`declare` returning its cost unconditionally) fails the footprint test's per-row and
  once-per-table assertions; dropping the key-only side array fails
  `CheckpointFrameTest.aRowWhoseKeyColumnIsNotInItsDataStillEmitsThatKey`. That second mutation
  **survived the first run**: no test covered a row whose key column is absent from its data, so
  the key was lost silently â the frame is the next build's seed, and an INSERT with an empty key
  re-folds under a different identity, collapsing every such row onto one. The test was written
  from that finding rather than the other way round.
  No migration (**V58 stays free**), no `specs/NNN-*`, no REST, gRPC, proto, DTO, configuration-key,
  metric-**name**, cache, S3-key or frontend change — only the internal representation of the fold
  and, as intended, the *values* of `delta.checkpoint.fold.bytes`. See `docs/delta-client-v2-guide.md`
  ("The first bound is heap").
- test-fixture-db-clock: The test fixtures are the fourth producer of a zone-independent
  `TIMESTAMP` column, and they say UTC out loud like the other three (issue #287, found working
  #286, which deliberately left them: about forty places, a sweep of its own size). A fixture
  seeding `CURRENT_TIMESTAMP` takes the clock in the **session's** zone, which pgjdbc sets from the
  JVM's, so off UTC it disagrees with the UTC the application writes — and a test comparing a
  seeded age against an application value is then deterministically red or green **for a reason
  that is not its own**, the #278/#279 class where the gate lies to a developer outside UTC.
  **The population was larger than the ticket's list, and finding that is what the guard bought:**
  the eight named files are 65 occurrences, but a first run of the extended scan surfaced two more
  spellings nobody had grepped for — `NOW()` in `BatchRetentionIntegrationTest` and, much the
  bigger set, **lowercase `now()` inside SQL string literals** across eleven further classes the
  ticket never named (`ParquetExportIntegrationTest`, `SegmentedRebaselineIntegrationTest`,
  `SqlGenerationConcurrentClaimIntegrationTest`, `DeviceAuthRefreshContractTest` among them). 174
  rewrites in 27 fixture files; three of the four statements in
  `DeltaBatchParquetQueueRestContractTest` already carried the right form — its lease-deadline
  arithmetic, where being wrong would have shown — which is what the ticket meant by "the correct
  shape is known where correctness happened to matter"; the fourth, a plain seed in the same file,
  did not.
  **The guard is #286's scanner with two more roots** — `src/test/java` and
  `src/test/resources/*.sql` — plus the shape-and-count exemption machinery of #280
  (`RawTimestampReadConventionTest`), because a test tree carries two things production SQL does
  not. **A `TIMESTAMPTZ` column is the exemption that matters**: for
  `device_authorizations.expires_at`/`created_at` (V21) the bare form is the *correct* one — the
  value is an instant, not a wall clock — and wrapping it yields a `timestamp` PostgreSQL then
  reinterprets in the session's zone on assignment, i.e. the fix would be the defect. It is the
  only such hit in the whole tree, established by mapping every occurrence to its column and every
  column to its migration rather than by inspection. The other exemptions are prose in classes with
  no database access, plus the one bare read `DatabaseClockUtcIntegrationTest` needs to measure how
  far the session's clock is from UTC. **The scanner's own file is the single file-wide exclusion**
  and it is checked rather than argued: its literals are the scan's input, so it must still carry
  the banned shapes (a stale exclusion hides whatever is written there next) and it must contain no
  `JdbcTemplate`/`EntityManager`/`DataSource`/`@Sql` **outside comments and literals** — read that
  way because the assertion itself, and the Javadoc explaining it, name those types in order to
  talk about them.
  **The third acceptance criterion is answered no, and the reason changes rather than
  disappears.** `TimestampRoundTripIntegrationTest` still does not switch the JVM's default zone.
  The hazard it named — a leaked non-UTC session reaching an unrelated fixture's bare
  `CURRENT_TIMESTAMP` — is what this ticket closes, but `TimeZone.setDefault` is a mutation of the
  whole process, shared with the background workers of ~24 cached contexts, and a pooled
  connection's session zone is fixed when it is **opened**, so it outlives the method that set it:
  the blast radius is the suite, not the test. What such a connection can still reach is smaller
  but not empty — a `TIMESTAMPTZ` column read into a `LocalDateTime` converts through that zone,
  and `DatabaseClockUtcIntegrationTest` reads the session clock on purpose. And nothing is bought
  that the repository does not already have safely (`SET LOCAL`, undone by its transaction) —
  which, stated rather than implied, is **not** a substitute here either: the conversion that test
  guards is Hibernate's, keyed on the JVM's zone and not the session's, so the CI blind spot stands
  and `TimestampProducerConventionTest` is what closes it.
  Test and documentation only: no production code, REST, gRPC, proto, DTO, migration (**V58 stays
  free**), `specs/NNN-*`, configuration-key, metric, S3-key or frontend change. Mutation-proven in
  both directions — restore one bare `CURRENT_TIMESTAMP` in `test-data.sql` and the scan names that
  line; leave an exemption whose file no longer matches its shape and count and the staleness check
  fails (observed for real mid-run, at 31 occurrences against a budget of 2). See `README.md`
  ("Time zones").
- db-clock-utc: The database clock — the third producer of a zone-independent `TIMESTAMP` column —
  says UTC itself instead of inheriting it from the session zone (issue #286, found working #282 and
  filed rather than folded in). #282 brought every **Java** producer to one convention and removed
  `hibernate.jdbc.time_zone`; six statements let **PostgreSQL** stamp the value, and PostgreSQL
  resolves `CURRENT_TIMESTAMP` in the session's zone, which pgjdbc sets from the JVM's default at
  connect time — measured on #282, where `SHOW TimeZone` reported the JVM's zone. Off UTC those six
  wrote local wall clock into columns every other path fills with UTC, and two of them
  (`refresh_tokens.revoked_at`, `account_plugins.last_used_at`/`updated_at`) sit on `Instant` fields
  whose entity writer always binds UTC — so one column received two different clocks.
  **Option 1 of the ticket, and the DB stays the time source.** `CAST(current_timestamp AT TIME ZONE
  'UTC' AS timestamp)`, the expression `JpaBatchParquetArtifactRepository.nextCatalogWatermark`
  already carried. Option 2 (bind `:now`) was rejected for the reason the ticket gave: it moves the
  clock into the application, and one clock across pods that disagree about the time is what #245
  chose deliberately for the queue markers. JPQL has no `AT TIME ZONE`, so the six become
  `nativeQuery = true` — SQL inside `@Query`, a contract neither the compiler nor CI checks, which
  is why the wired half is driven by the real statements rather than asserted from the source.
  **Two guards, because neither can do the other's job.** `DatabaseClockConventionTest` is static
  and scans string literals of `src/main/java` — SQL reaches PostgreSQL from here as a string, so
  this is the *opposite* use of `AsyncExecutorQualifierTest.strip`'s literal mask from #282's and
  #280's guards, which is why all three share one stripper. `CURRENT_TIMESTAMP`, `now()`,
  `clock_timestamp()`, `statement_timestamp()` and `transaction_timestamp()` fail unless
  `AT TIME ZONE 'UTC'` follows; `LOCALTIMESTAMP` and `CURRENT_DATE` fail outright, since they have
  already resolved the session zone and returned a value with none left in it, so wrapping would
  reinterpret rather than convert. `DatabaseClockUtcIntegrationTest` is the wired half and has
  teeth **in CI**, which the #282 round trip deliberately does not: it moves the session zone to
  `America/Los_Angeles` with `SET LOCAL` — undone by the transaction it runs in, where a plain
  `SET` would ride the pooled connection into another cached context and make this file the
  #226/#245 contamination it is protecting against — asserts the offset is really there before
  asserting anything about a column, then drives each of the six statements and reads the raw
  column back. Mutation-proven: restoring one bare `CURRENT_TIMESTAMP` reddens the scan and exactly
  one wired case.
  **Two populations are named as out of scope rather than left implied.** Eleven **applied**
  migrations declare columns `DEFAULT CURRENT_TIMESTAMP`; an applied migration is never edited, and
  those defaults cannot fire in production anyway — every INSERT on those tables goes through JPA
  with the column mapped, and the one native INSERT (`insertPendingIfAbsent`) binds its own `:now`.
  New migrations are held to the convention above an anchor of **V57**, a constant set once, the
  shape `MigrationDocumentationConsistencyTest` already has over these files. And ~40 test fixtures
  seed rows with the bare form: wrong in the same way, red only outside UTC, and a sweep of its own
  rather than a consequence of this one (**#287**).
  **Already-written rows**: on a UTC deployment the wrapped expression is byte-for-byte the old one,
  so no row changes meaning and there is no data migration; rows written by a non-UTC session —
  local development — shift by that session's offset. `ENV TZ=UTC` and `ContainerTimeZoneContractTest`
  (#280) stay, their role for the session zone dropping from load-bearing to belt-and-braces while
  they keep earning their place on logs. No REST, gRPC, proto, DTO, **migration (V58 stays free)**,
  `specs/NNN-*`, configuration-key, metric, S3-key or frontend change; the three repository methods
  keep their names, signatures and semantics — only the statement behind them says which zone it
  meant. See `README.md` ("Time zones").
- utc-write-convention: A zone-independent `TIMESTAMP` column has one producer, and the conversion
  that made two of them necessary is gone (issue #282, the write side #280 deferred). `src/main`
  held 65 `LocalDateTime.now()` calls in the legacy aggregates and 44
  `LocalDateTime.now(ZoneOffset.UTC)` calls in delta, and
  `spring.jpa.properties.hibernate.jdbc.time_zone: UTC` made **exactly the first set correct**,
  shifting the second by the JVM's offset — invisible on a UTC JVM, the #279/#280 blind spot again.
  **Outcome 2 of the ticket: the setting is removed and every producer yields UTC directly.**
  #280 had rejected that option because it "repairs 44 places and breaks 65"; normalising the
  producers is what this ticket is, so the option became available — and two facts, both established
  here rather than assumed, made it the right one. **The measurement that unblocked it**: on a JVM in
  `Asia/Jerusalem` with the setting pinned to a *third* zone (`America/New_York`), an `Instant` field
  on a `TIMESTAMP` column stored the UTC wall clock **unchanged**, while a `LocalDateTime` moved. So
  `Instant` binding never consulted the setting at all, and the ~15 `TIMESTAMP` columns held as
  `Instant` (`refresh_tokens`, `account_plugins`, `plugin_configs`, `admin_action_logs`,
  `comparison_results`, `file_comparisons`) — whose producers have no zone knob at the call site and
  so could not have been repaired by any convention — were never at risk. That was the one thing
  capable of making outcome 2 a much larger ticket, and it is now pinned by a test rather than left
  as a measurement in a comment. **The fact that decided against outcome 1**: `toInstant(ZoneOffset.UTC)`
  appears in **22 DTO files** across `batch/`, `site/`, `error/`, `upload/` and `delta/`, so the whole
  presentation layer already reads an in-memory `LocalDateTime` as a UTC wall clock — a convention
  `DeltaTimestampsTest` has asserted since 023 r3. Keeping the setting and standardising on
  `LocalDateTime.now()` (the 65-call majority, and the cheaper diff) would have made every
  Hibernate **read** return JVM-local wall clock and all 22 files emit the wrong instant off UTC.
  Outcome 1 was not the conservative choice; it was the one that contradicted the layer that already
  had a convention. What ships instead: `LocalDateTime` in memory equals the column equals UTC, on
  every path at once — JPA, raw JDBC (#280), the native `clock_timestamp() AT TIME ZONE 'UTC'`
  catalog watermark, and the DTOs — with no conversion anywhere.
  **Already-written data (the ticket's fourth criterion, answered rather than waved at)**: on a UTC
  JVM the removed conversion is the identity, so no stored row changes meaning and there is no data
  migration; the deployed container has declared `TZ=UTC` since #280. Rows written by a JVM outside
  UTC — local development only — shift by that JVM's offset.
  **The guards are two, because neither can do the other's job.** `TimestampProducerConventionTest`
  is static and bans the zero-argument `now()` in `src/` — `LocalDate` included, since that date
  picks which monthly partition of `error_logs` a UTC `occurred_at` lands in — and asserts in the
  same class that `hibernate.jdbc.time_zone` is **absent**, because with the setting back the ban
  would enforce the wrong producer. It reuses `AsyncExecutorQualifierTest.strip` (literal mask
  included) and reads configuration with whole-line comments blanked, after the first draft failed
  on the very comment recording why the setting is gone — a hazard its own test now pins.
  `TimestampRoundTripIntegrationTest` is the end-to-end statement #280 wanted and refused: write
  through JPA, read the same column through `JdbcTemplate`, require equality. With the conversion in
  place that test is red on every non-UTC JVM — #279 recreated by its own guard — and removing the
  conversion is what makes it true. **Where the teeth are is stated rather than assumed**: it runs in
  the ambient zone, so on a developer's machine outside UTC it is mutation-sensitive, while in CI —
  which runs in UTC, where the removed conversion is the identity — it would stay green, so what
  stops the setting coming back there is the static guard, which asserts its absence directly in
  every environment. **A cut that switched the JVM default zone (UTC, `Asia/Jerusalem`,
  `America/Los_Angeles`) to buy teeth in CI was written and withdrawn in review**, and the reason is
  worth keeping: pgjdbc takes a connection's PostgreSQL session zone from the JVM default *at connect
  time*, and this suite shares one database and one pool across cached contexts with
  `minimum-idle: 0` and a ten-second idle timeout — so a connection opened inside such a window
  carries a non-UTC session zone back into the pool, and a later JPQL `SET … = CURRENT_TIMESTAMP`
  from an unrelated test writes a local wall clock into a column everything else fills with UTC. That
  is the #226/#245 class of silent, order-dependent contamination, and much worse than the blind spot
  it was buying — the hazard is created by the very pgjdbc behaviour this entry documents two
  paragraphs down. Mutation-proven where each guard can be: restore the setting and the static guard
  goes red anywhere (and the round trip goes red off UTC); restore one bare `now()` and the scan goes
  red.
  **Two simplifications are consequences, not tidying**: `ChangelogSegmentQueueMarkerClobberTest.asStored()`
  (#278, part B) existed only to reapply the binding's conversion so a repository write could be
  compared with the raw column in any zone — it is the identity now and is gone, and with it the only
  entry of `RawTimestampReadConventionTest`'s allowlist. That test's scoping case was rewritten to
  drive a synthetic exemption rather than deleted as its own instruction proposed, since scoping is
  what the next entry will depend on and a test asserting nothing was the thing that instruction
  objected to.
  **Deliberately out of scope, and named rather than implied**: the 6 JPQL `SET … = CURRENT_TIMESTAMP`
  writes are a *third* producer, the database clock. Measured here: `SHOW TimeZone` reports the JVM's
  zone, because pgjdbc sets the session zone from it — so off UTC those statements write local wall
  clock into the same columns. Rewriting them as bound parameters moves the time source out of the
  database, which #245 chose deliberately for the queue markers, so it is its own decision and is
  filed rather than taken (**#286**). `ENV TZ=UTC` and `ContainerTimeZoneContractTest` (#280) stay: their role
  changes from load-bearing to belt-and-braces plus that session zone. No REST, gRPC, proto, DTO,
  migration (**V58 stays free**), `specs/NNN-*`, configuration-key *name*, metric, S3-key or frontend
  change. See `README.md` ("Time zones").
- batch-parquet-retention-hold: Changelog retention consults the third durable consumer of raw
  segments — the completed-batch Parquet build — and the two windows it cannot cover now say so
  instead of retrying into the same ending (issue #244, filed by review round 1 of PR #235 as
  bucket C2 of #212 and pre-existing before it). `batch_parquet_artifacts` is the durable queue of
  the 036/038 finalization and every attempt replays the batch's **raw** segments
  (`findByBatchIdOrderByFirstSeq`) — on the worker's backoff retries, on a 039 admin requeue, on
  the 037 legacy backfill — while `ChangelogRetentionService.prune` consulted only #212's two queue
  markers. A batch checkpointed and pruned while its artifact row was still `PENDING`/`FAILED`
  therefore lost its replay input permanently.
  **The prune predicate is extended, and the unit of the decision is the batch.** A below-checkpoint
  segment whose batch has an artifact row in `BatchParquetArtifactStatus.UNFINISHED`
  (`PENDING`/`BUILDING`/`FAILED`) is held back, all of that batch's segments together — a *partial*
  prune is worse than an empty one, since `expectedRowCount` is derived from the segments actually
  loaded, so the row-count guard agrees with the truncation and the artifact publishes `READY`
  silently missing rows. Counted on
  **`delta.retention.segments.held-back{reason=pending_batch_parquet}`** (a third tag value,
  registered at zero, nothing renamed) and named in the same per-site WARN. **Unlike #212's
  hold-back this one is bounded by construction**: a row leaves `UNFINISHED` after
  `delta.batch-parquet.max-attempts` (~1 h) as `READY` or `ABANDONED`, so it needs no age or count
  bound of the prune's own. The census is **one query per pass** over the candidate batch ids
  (`findBatchIdsWithStatusIn`), never one per segment, and the predicate travels **with** the
  conditional DELETE as a `NOT EXISTS` — the #212 rule, against the race that is real here: a lazy
  backfill or an admin requeue committing between retention's read and its delete creates exactly
  the work row that needs those segments. A refused delete whose markers still read processed can
  only have been refused by that predicate, and is counted as such.
  **The two windows the hold-back deliberately does not cover are the DoD's second half, and they
  are made explicit rather than closed.** `READY` and `ABANDONED` are terminal and prunable, so an
  `ABANDONED` row requeued a week later (039) and the legacy backfill of a pre-036 batch with no
  rows at all (037) can both find the segments gone — retention had nothing to consult when it ran.
  Before this, the replay's `IllegalStateException("Batch has no published changelog segments")`
  went into the generic catch as a *transient* failure: ~an hour of identical retries to reach the
  same `ABANDONED`, with the reason buried under them. New `BatchSegmentsUnavailableException` is
  classified **permanent** (abandoned on the first attempt, message naming retention, a wipe and a
  re-baseline as the takers), the admin requeue refuses with **409** (`ArtifactUnproducibleException`,
  a subclass of `ArtifactNotRequeueableException` so the route's existing catch and its documented
  409 are unchanged) instead of queueing an attempt whose only ending is that abandon, and the
  backfill logs the unproducible batch instead of answering 0 silently before the download 404s.
  **The residual is documented rather than implied**: a batch pruned only *in part* while all its
  rows were terminal can still be requeued or backfilled and renders only the surviving segments.
  In none of these cases are the records lost — they are in the site's checkpoint; the per-batch
  artifact is.
  Tests first and mutation-proven: with the census disabled four unit tests go red, with the
  permanent classification reverted one, with the requeue refusal removed one; the JPQL half of the
  DELETE predicate — SQL inside `@Query`, which neither the compiler nor CI catches — is driven
  against the real statement by an integration test, as #212's marker half already was. The
  admin-queue contract fixture now seeds the batch's segment (with both queue markers stamped, so
  the global site-blind queues cannot claim it) and gained the 409 case. No REST **route**, gRPC,
  proto, DTO, migration (**V58 stays free**), configuration-key, metric-**name**, S3-key or frontend
  change. See `docs/delta-client-v2-guide.md` ("Retention does not delete unprocessed work"),
  `docs/cr-unified-batch-parquet.md`.
- utc-read-convention: A zone-independent `TIMESTAMP` column has one documented reading convention,
  and the JVM zone the two paths agree in is declared rather than inherited (issue #280, from the
  #278/#279 review). Two conventions existed with nothing asserting they matched: **Hibernate**
  (`hibernate.jdbc.time_zone: UTC`) reads a bound `LocalDateTime` as JVM-local wall clock and stores
  that instant in UTC, converting back on read — symmetric, so self-consistent in any zone; **raw
  JDBC** (`ParquetExportCatalogDao`, the only such reader in `src/main`) does not convert, so it
  returns the column's own UTC value. Identical on a UTC JVM, off by the zone's offset elsewhere —
  #279's mechanism. **Option 1 + guard + a UTC container; option 2 rejected on a fact the ticket
  lacked**: dropping `hibernate.jdbc.time_zone: UTC` unifies the readers and splits the writers —
  `src/main` has 65 `LocalDateTime.now()` calls (correct *because* of the conversion) and 44
  `LocalDateTime.now(ZoneOffset.UTC)` calls in delta (already UTC, converted twice), so it repairs
  44 places and breaks 65 and is coherent only after all 109 producers are normalised (**#282**).
  The three catalog reads become `rs.getObject("produced_at", LocalDateTime.class)` — a narrow fix
  and not a restatement: `getTimestamp(col).toLocalDateTime()` cancels its own conversion for every
  value *except* a stored wall clock in the JVM zone's DST gap, which `Calendar` resolves forward
  (correcting `commit-gate-outside-ci`'s "net identity" below). The guard is **static** by decision:
  `RawTimestampReadConventionTest` bans `rs.getTimestamp`, `Timestamp.valueOf` and `new Timestamp`
  across `src/`, because the obvious "read both ways and compare" guard is red on every non-UTC JVM,
  i.e. #279 recreated by its own prevention; it reuses `AsyncExecutorQualifierTest.strip` (now
  package-private, literal mask included, since its fixtures are sources in string literals) and
  carries one exemption with its reason (`ChangelogSegmentQueueMarkerClobberTest.asStored`), which
  fails once stale. The container's zone was an accident of the base image and is now a contract:
  `ENV TZ=UTC` in both runtime stages — through `TZ`, not `-Duser.timezone` in `JAVA_OPTS`, which
  callers replace wholesale (`docker-compose.prod.yml`) — held by `ContainerTimeZoneContractTest`
  (every runtime stage declares UTC; no manifest pins another zone). Both mutation-proven. No REST,
  gRPC, proto, DTO, migration (**V58 stays free**), configuration-key, metric, S3-key or frontend
  change; `hibernate.jdbc.time_zone: UTC` is untouched, so no written row changes meaning. See
  `README.md` ("Time zones").
  **Review round 1 found both guards blind in the same direction — passing while the thing they
  forbid is present.** The manifest scan read only `KEY: value`, so the **canonical Kubernetes env
  form** — `- name: TZ` on one line, `value: …` on the next, which is how a `Deployment` sets a
  variable and which wins over the image's `ENV` — was invisible: a manifest could pin
  `Europe/Berlin` with every assertion green, i.e. the container contract defeated in the one place
  it is actually written. All three spellings are read now (assignment, two-line env entry, flow
  mapping), a `valueFrom` whose value is not a literal reads as unresolved rather than as absent so
  the guard fails closed on what it cannot prove, and the reader has tests of its own. And the
  source ban exempted a whole **file** where its reason covered one **line**: the next
  `rs.getTimestamp` added to `ChangelogSegmentQueueMarkerClobberTest` — the one class whose subject
  is this very conversion — would have passed unseen. The exemption is scoped to a shape and a
  count, so a second use is a new decision rather than a consequence of the first. Both fixes are
  mutation-proven (a `- name: TZ` env entry in `deployment-backend.yaml`; a `getTimestamp` added
  beside the exempted `Timestamp.valueOf`).
- commit-gate-outside-ci: The per-task gate stopped lying in both directions (issue #278, folding
  **#279**; both found finishing #205/PR #255, both claimed `build.gradle.kts`, so they could never
  have run in parallel). **Part B — red where nothing is broken**:
  `ChangelogSegmentQueueMarkerClobberTest` (#245) failed two methods, deterministically outside UTC,
  on a branch whose diff was five markdown files — and the gate is mandatory with `--no-verify`
  forbidden, so a docs-only commit cost a cycle chasing somebody else's test (#207/#226's class).
  **The ticket's diagnosis was wrong**: it named the read (`rs.getTimestamp`) and its prescribed
  `getObject(col, LocalDateTime.class)` is a **no-op** — `getTimestamp(...).toLocalDateTime()` is a
  net identity. The shift is the **write**: `hibernate.jdbc.time_zone: UTC` makes Hibernate read a
  bound `LocalDateTime` as JVM-local wall clock and store the instant in UTC. Production is symmetric
  (writes and reads through Hibernate; the columns are compared against the database's own
  `CURRENT_TIMESTAMP`); this class deliberately reads the **row** through `JdbcTemplate` (#245's
  reason), where it is not. Now binds a JVM wall clock as production does and expects the stored form
  (`asStored`, identity in UTC); green under `TZ=UTC`, `Asia/Jerusalem`, `America/Los_Angeles`,
  `Australia/Sydney`. Pinning the test JVM's zone (option 3) **not taken** — a build-wide invariant
  that hides this class rather than showing it. No other `getTimestamp` + `LocalDateTime` in
  `src/test`; the three in `ParquetExportCatalogDao` are production and are **#280**. **Part A —
  green where something is broken**: the journal ships to both files, and nothing held it — the
  omission is invisible in a PR touching one file. #205 fixed one miss and answered "review habit";
  four days later three more were missing (`double-nan-sql-literal`, `adopt-path-side-effects`,
  `signed-nan-classification`). The journals are unequal, but 13 of the 16 differences are the block
  `AGENTS.md` stopped carrying and resumed, and entries are only **prepended**, so the anchor
  `042-parquet-phase-metrics` never moves — one constant, the `MigrationDocumentationConsistencyTest`
  (#104) shape. `AgentJournalConsistencyTest` asserts presence above the anchor, no duplicate within
  either file (#205 found `split-scratch-ceilings` twice, the copies differing in the clause #153 made
  stale), and — added here — the same relative **order** in both, an entry backfilled into the wrong
  place being the same defect one step quieter; that found a pre-existing inversion
  (`split-scratch-ceilings` ahead of `ingestion-commit-no-s3` while #147 is newer than #138), fixed by
  moving the entries. All three mutation-proven, red before the backfill on exactly three slugs.
  `build.gradle.kts` already declared both documents as test inputs; the hook's docs-only branch runs
  **`com.bitbi.dfm.documentation.*`** rather than one class, since naming classes one by one is how
  the next guard is added and never run. Test, docs and hook only: no production code, REST, gRPC,
  proto, DTO, migration (**V58 stays free**), configuration-key, metric, S3-key or frontend change.
- retention-no-s3-in-transaction: The changelog retention pass no longer holds a HikariCP connection
  across its object deletes (issue #234). `ChangelogRetentionService.prune` was `@Transactional`
  around everything, so the batched `DeleteObjects` round trip ran with the pass's transaction — and
  every row lock it had taken — still open, on the nightly tick, per site, serially, for a hold
  proportional to the site's backlog; the pool floor arithmetic (#161) assumes background work
  releases between statements, and every neighbour already states the invariant (#147, #164, #176) —
  retention was simply never named by them. **The #164 shape, nothing more**: the wrapping
  `@Transactional` is gone, the projection read and each conditional row delete are short
  transactions of their own, the S3 half runs with nothing open, and a `refuseInsideTransaction()`
  guard is checked before anything is read (a caller that wrapped the pass would restore the hold
  with every assertion still passing). The other two DoD items were already delivered by #212's
  review round 1: one batched 1000-key `DeleteObjects`, and row first / object after the delete
  reported success, so a crash between them leaves an unreferenced object for the #158 sweep.
  **The one behaviour change is stated rather than implied**: partial progress now stands where it
  used to roll back — the intended direction (a pruned row is durable work), and why the
  failed-object-delete catch stays. **Six review rounds, all the same asymmetry**: durable partial
  progress needs durable accounting, so the object delete, the held-back counters, their WARN and
  the `Pruned N` line all moved into the `finally` (an exception inside the loop used to leak
  precisely the objects the row-first ordering exists to bound, and the #212 stuck-backlog alarm
  read zero for a pass that had just observed the backlog); the reporting is attempted step by step,
  since one `try` around four statements still half-emits the alarm; a reporting failure is logged
  **as a reporting failure** rather than swallowed (which loses it) or rethrown (which sends an
  operator to a healthy site through `CheckpointScheduler`'s generic catch); the swallow while
  unwinding is one helper, tightened to `Throwable` bar `VirtualMachineError`, because a teardown
  `NoClassDefFoundError` would both replace the loop's exception and escape
  `catch (RuntimeException)`, ending the whole tick; keys are flushed every 1000 **during** the
  loop, and handed over as a copy; and the chunk lines are chunk-accurate. Test corrections of the
  same class: the annotation guard read only the method-level `@Transactional` (a class-level or
  `jakarta` one would have restored the hold with the assertion green), one unit assertion was
  **vacuous**, one test's `verify` passed through a swallowed NPE, and the integration spy's stub
  registration raced (#119/#159/#226's flake class). **The cost is written down beside the benefit**:
  the hold drops, the number of transactions rises to one per pruned segment, each subject to the
  30 s `connection-timeout` — the deliberate trade of this shape everywhere it is used. The finding
  **not** taken is that transaction count over an unbounded set under `buildLock`, which can starve
  the later sites of a tick; it needs native SQL and belongs to **#193**, which now carries the
  evidence. No REST, gRPC, proto, DTO, migration (V57 applied, V58 free), configuration-key, metric,
  S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("No S3 inside the retention pass").
- docs-recent-changes-drifts: Four accumulating documents now describe the repository they are about (issue #205, folding **#218**); none is a code defect, all four are the "one document contradicts another about the same place" case, and they share no files with each other or with product code. **The guide's connection floor said four long ticks**: #158 added `DeltaS3OrphanSweeper` as a fifth `Cost.LONG` tick and moved the floor to `5 long ticks + 2 request reserve = 7`, and `application.yml`, the #158 entry and `BackgroundConnectionDemandTest` (deriving the term from `ScheduledTaskInventoryTest.longRunningTaskCount()` — four annotated `Cost.LONG` tasks plus the programmatic `BatchRetentionScheduler` cron) all say five; the guide was the only surface left on the old number, because round 4 of #158's review fixed `application.yml` and not the guide. It says five. **`AGENTS.md` was missing `prefix-walk-paged`** (#199 wrote it to `CLAUDE.md` only) and carried `split-scratch-ceilings` **twice**, the copies differing exactly in the clause #153 made stale — an assertion and its superseded variant in one file, which an agent reading top to bottom resolves by accident; the entry is restored between `test-profile-scratch-directory` and `s3-orphan-sweep` (its `CLAUDE.md` position) and the stale duplicate deleted. **`README.md` documented `./gradlew contractTest`** (#218), which `build.gradle.kts` does not register — it declares `test` (with `-PexcludeIntegration`) and `integrationTest` — so it names the supported gate, matching "Commands" and the gates table, with `--tests '*ContractTest'` for one class; a real `contractTest` task was rejected as a new gate nobody asked for. **`docs/cr-bitbi-delta-sql.md` residual risk 3** described the delta-SQL queue holding a connection across S3 as a live trade-off, retired by #164 (the claim and mark are short transactions; the class Javadoc, the guide and the #164 entry say so) — removed rather than reworded, and the list renumbers, the retention item keeping #212's narrowing. **The DoD's third item — a guard for the missing entry — is answered yes, reversing what the ticket was written to say.** Its census of 2026-08-19 found one omission and three same-day merges landing in both files; re-run four days later, `AGENTS.md` is missing **three more** fresh entries, each written to `CLAUDE.md` by its own PR — `adopt-path-side-effects` (#246), `double-nan-sql-literal` (#233), `signed-nan-classification` (#238). One omission is a slip, four in a week is a mechanism, and the mechanism is that the omission is **invisible in the diff** of a PR touching only one file, which no review habit catches. The ticket's other argument — a guard needs a hand-placed boundary, "a second convention maintained by nobody" — is the half that is wrong: the journals are genuinely unequal (81 slugs to 97, 13 of the 16 differences being `033`–`042` plus `tag-driven-dev-deploy`, `plugin-secret-reveal`, `agent-migration-doc-consistency`, which `AGENTS.md` stopped carrying and later resumed), but entries are only prepended and never removed, so the anchor at the end of that gap (`042-parquet-phase-metrics`) never moves — one constant set once, the shape `MigrationDocumentationConsistencyTest` (#104) already has over these two files. Above it the predicate is mechanical with no false positive. Building it needs the three entries backfilled first, so it is **#278**, not this branch. Documentation only: no product code, test, REST, gRPC, proto, DTO, migration (**V58 stays free**), configuration-key, metric, S3-key or frontend change.
- unpaired-sql-started: A lost SQL-generation unique claim writes `SQL_GENERATION_ADOPTED` so
  the account's plugin log is not left with an unpaired `SQL_GENERATION_STARTED` (issue #260,
  the gap #246 named and left). New action type, V57 widens `chk_plugin_audit_logs_action_type`;
  metadata names the adopted generation and the winner's key; Logs tab label "SQL Already
  Generated". Pairing invariant pinned: every STARTED exit writes a terminal, documented
  exceptions write neither. `SQL_REGENERATION_*` stay (#190). No REST/gRPC/proto/metric-name
  change. See `docs/020-sql-generation-optimization.md`.
- checkpoint-scratch-reserve: A completed-batch backlog can no longer fill the Parquet scratch
  directory for the length of the 02:00 sweep and abort every site's nightly checkpoint (issue
  #193). Batch writers may use at most `delta.parquet.max-scratch-bytes` minus
  `delta.checkpoint.max-frame-temp-bytes` — the declared size of the largest scratch file the
  checkpoint path holds, and it holds only one at a time (#178). Checkpoint writers still see
  the whole budget; unbounded ignores the reserve. Existing failure modes unchanged; still off
  `delta.checkpoint.builds.aborted`. No new key, no migration (**V57 stays free**). See
  `docs/delta-client-v2-guide.md`.
- nonfinite-decimal-storage: A non-finite / unparseable decimal stays NULL for every destination,
  Parquet and SQL agreeing; destination-aware storage (keeping NaN on bare `numeric` /
  `double precision`) is not re-introduced (issue #240, the fork PR #232 reverted). SQL data
  cells of a Parquet-DECIMAL column that arrived as `double_value` / a non-finite
  `string_value` are NULL like the artifacts, not `'NaN'`; keys of that combination stay
  skipped (#233). `parseDecimal` trims, so `" 1.5 "` is stored rather than counted
  `malformed`. The guide names the key-skip as SQL-only. No migration (V57 stays free), no
  `specs/NNN-*`. See `docs/delta-client-v2-guide.md`.
- scheduled-interval-floor: A `@Scheduled(fixedDelayString)` of `0` no longer busy-loops, and a
  negative value no longer fails Spring's parser without naming the key (issue #251).
  `ScheduledIntervalValidator` walks every interval placeholder at startup and refuses `< 1`
  naming the key and the value, so a newly added key cannot ship unvalidated;
  `ScheduledTaskInventoryTest` keeps the two scans in agreement. `initialDelayString` of `0`
  stays fire-immediately. `AccountProperties` now quotes `account.max-concurrent-batches`.
  No migration (**V57 stays free**). See `docs/delta-client-v2-guide.md`.
- closed-status-labels: A closed ticket keeps no live `status: *` label (issue #257). `/merge` removed only `ready to merge` + `in review` from the `Closes #<n>` issue, so a ticket closed any other way kept whatever it had (#89 still read in progress a month after it shipped). Commands query-then-remove every `status:*` actually present (`gh issue edit --remove-label` 404s on a missing name — a fixed list *is* the defect); `.github/workflows/strip-closed-status-labels.yml` is the backstop on every close plus a weekly sweep. A scheduled auto-strip is worth having here (mechanical, no false positive) and was declined as a journal guard on #205. Docs, commands and one workflow — no production code, no migration (V57 free).
- queue-marker-clobber: A queue's mark cannot un-mark the other (issue #245). Both workers
  saved the whole entity captured at claim, no `@Version`; since #164 the claim lock is
  released before S3, so one queue's save could NULL the other's marker. After #212 that
  held the segment back from pruning. Targeted `UPDATE ... SET plugin_sql_at` /
  `egress_at WHERE id = ?` — no migration, V57 stays free. A mark of A also leaves B's
  retry columns intact. See `docs/delta-client-v2-guide.md`.
- dbf-column-types: DBF SQL generation receives column types from the site's `TableSchema`
  (`DbfColumnType.fromSqlType`) instead of `Map.of()`, so empty `I`/`Y` become `0` and a
  non-numeric cell in a numeric column is quoted rather than emitted raw (issue #263).
  Without a schema the column stays Character. No migration (V57 free). See
  `docs/bitbi-integration.md`.
- liveness-teardown-fk: `DeltaSessionLivenessIntegrationTest.cleanUpSeededData` no longer loses a
  race against its own ingestion (issue #265). #226/#228 already swept the two non-cascade FKs
  onto `batches` by the relationship each uses; a session commit landing between those
  statements still blocked `DELETE FROM batches` as an opaque `DataIntegrityViolationException`
  of the class's own `@AfterEach`. **The constraint is `changelog_segments_batch_id_fkey`**
  (V30); the twin is `fk_account_plugins_baseline_batch` (V25 RESTRICT);
  `error_logs.batch_id` is not a blocker (V22 CASCADE). Shape: quiesce the in-process gRPC
  server **and** retry the teardown once after re-sweeping; a remaining failure names
  `SQLSTATE` and the constraint. `SeededSiteTeardown`, tests first outside
  `**/integration/**`. Test-only — no production code, REST, gRPC, proto, DTO, migration
  (**V57 stays free**), configuration-key, metric, S3-key or frontend change.
- sql-queue-pod-refusal: The delta-SQL queue can tell a pod-level refusal from a segment's own
  failure (issue #261). Shared parent `PodLevelAbortedException`: the queue rethrows every
  subclass, spends no attempt, moves neither `deferred` nor `poisoned`. Semaphore timeout is
  `SemaphoreTimeoutAbortedException` (before any per-segment work). Wrapped S3 stays
  per-segment — a missing object should poison; an outage that outlasts the doubling window is
  an incident either way. No migration (V57 free). See `docs/delta-client-v2-guide.md`.
- error-toast-401: The global error toast handler no longer speaks out of turn on
  every 401 path (issue #239, the four routes #225 documented rather than closed).
  A failed refresh rejects the original Axios 401, not the Auth0 error
  (`error.cause`), so `.response` and `.config` survive and `suppressErrorToast`
  holds. The 401 interceptor owns the refresh-attempt taxonomy (named reason, or
  silence + logout on expired token) and marks the rejection; leftover 401s
  (refresh not initialized, or already retried) toast "Your session is no longer
  valid. Please sign in again." A successful refresh still retries via
  `apiClient.request`, but the inner pass toasts once and the outer pass sees the
  mark. Frontend only; no `App.tsx` change. See `CLAUDE.md`.
- failing-first-checkpoint: A first checkpoint build that keeps failing is no longer the same
  payload as one that is not due yet (issue #224, the bound #213 left open). Every whole-site abort
  left `last_checkpoint_seq` at 0 with no `checkpoints` row, so thirty failed nights carried
  byte-for-byte the "No checkpoint yet" payload of an afternoon ingest. Bounding by lag magnitude
  would have reported the largest first `FULL_SNAPSHOT` as critical on day one. **Shape 2**: V56
  adds nullable `last_checkpoint_build_abort` / `_abort_at` / `_message`, written from
  `CheckpointScheduler`'s catch only while the pointer is still 0. A healthy build writes nothing;
  a wipe and a re-baseline drop it. Discard and shutdown-cut deferral are not recorded. Both
  sync-state projections and bulk health carry the reason; the diagnosis is admin-only. Frontend
  `first-checkpoint-failed` leaves the neutral wait (chip **Checkpoint failed**, pill
  **Checkpoint failed · 1.2k**). No gRPC, proto, configuration-key, metric-name, S3-key or route
  change. See `docs/delta-client-v2-guide.md`.
- double-nan-sql-literal: A non-finite `double` reaches Bit BI as a quoted literal, so the SQL is
  valid PostgreSQL (issue #233). `SqlStatementGenerator.formatJsonValue` rendered every `Number`
  through `toString()`, so a `real`/`double precision` cell holding `NaN`/`±Infinity` — which the
  extractor sends as `double_value` — produced `SET price = NaN`, where a bare `NaN` is an
  **identifier**: `ERROR: column "nan" does not exist`. **Invisible on this side**, which separates
  it from #215: generation succeeded, the file reached S3, the batch was marked processed, and the
  error surfaced only when Bit BI applied the file — taking the rest of it with it. Emitted as
  `'NaN'`/`'Infinity'`/`'-Infinity'`, which PostgreSQL coerces to the column's type. **Quoted rather
  than NULLed, and the asymmetry with #215 is the decision**: Parquet DECIMAL cannot hold the value
  (so NULL keeps the artifacts and the SQL agreeing), Parquet DOUBLE holds it natively (so NULL would
  *create* that disagreement and discard a value both consumers carry). **One combination is the
  exception and quoting made its worst case silent**: the rendering keys on the wire case while the
  writers key on the **declared** type, so a `numeric(p,s)` column arriving as `double_value` (the
  wire contract forbids it; nothing rejects it at ingest) is NULL in Parquet and `'NaN'` in SQL — as
  a *key* that was harmless only while the SQL was rejected, and `WHERE k = 'NaN'` now applies
  cleanly against a NULL baseline cell, matches nothing and diverges the mirror silently. So
  `hasUnrepresentableKey` becomes `unaddressableKeyReason` (the WARN names column and reason) and
  skips a non-finite `double_value` whose declared column materialises as a Parquet DECIMAL, asking
  `ParquetSchemaMapper.rendersAsParquetDecimal` — the field the writers build — rather than parsing
  the type name again (a bare `numeric` is Avro STRING and carries the token losslessly); an Avro-
  refused declaration answers *no* rather than throwing. **Round 4 widened the guard to
  `string_value`** — the identical silent divergence one wire case over, correcting the earlier claim
  that "a string is quoted anyway" settled it: quoting settles SQL *validity*, not which row the
  statement *addresses*. The counter stays one untagged series
  (`sql.generation.delta.records.skipped.unrepresentable_key`): the remedies differ and the WARN says
  which, but the alert is the same, and tagging an existing series breaks its dashboards. The **data**
  cells of that combination are newly silent and deliberately **not** guarded — that is coercion,
  #240's subject, which PR #232 reverted three times. The fix does not repair a file already written
  (`/sql-changes` returns stored objects): recovery is delete + generate or `reinit`. The DBF path's
  `formatValue` is guarded too through `ValueMapper.canonicalNonFinite` (widened, not copied — a
  second copy is exactly what #238 was), belt-and-braces: that branch is **unreachable** through its
  only production caller, since `DbfSqlGenerationStrategy` passes an empty `columnTypes` map — itself
  a finding (**#263**), which also makes the documented per-type handling dead. Mutation-proven (both
  branches removed → six methods red). No new metric, no REST, gRPC, proto, DTO, migration,
  configuration-key, S3-key or frontend change. See `docs/delta-client-v2-guide.md`,
  `docs/bitbi-integration.md`.
- poison-segment-backoff: One deterministically failing segment no longer stalls every other site's queue work (issue #243, after #212/#185). Both queues claim the **globally** oldest per-site head with `LIMIT 1` and the drain ended on the first `RuntimeException`, so a poison segment was offered first on every wake and nothing else in the fleet was produced; #212 made that stall permanent by holding pending segments back from retention. **V55** adds `plugin_sql_attempts`/`plugin_sql_retry_at` + `egress_attempts`/`egress_retry_at`: a failed attempt is recorded as a deferral (60 s doubling to 64x, the `delta.batch-parquet.retry-delay-seconds` shape) and the drain moves on. The backoff filters the **candidate row only** — the head-of-line `NOT EXISTS` is untouched, so the segment still blocks its own site (per-site seq order is a contract). **Poison-skip rejected with reasons**: a skip discards that batch's SQL/delta file permanently (nothing re-drives a stamped marker) while the causes are operator-repairable, i.e. exactly the silent loss #212 stopped — so attempts escalate reporting, and batch retention stays the one bounded ending. Loudness: `sql.generation.delta.segments.deferred` / **`delta.egress.errors`** (the `sql.generation.errors` twin the egress side lacked) per failure with a WARN; past `*-poison-after-attempts` (7 ≈ 1 h) an ERROR naming segment/site/seq/next retry and `delta.egress.segments.poisoned` / `sql.generation.delta.segments.poisoned` — a census, not a rate; all four registered at zero. `MemoryPressureAbortedException` (#181) is exempt and still ends the drain (systemic, self-repairing — #150/#162/#178). Deferral is a targeted UPDATE with the marker predicate (two replicas can attempt one segment since #164; also keeps clear of #245's whole-entity clobber), and a reinit clears the retry state with the marker. New keys `delta.egress.{retry-delay-seconds,poison-after-attempts}`, `plugin.sql-generation.delta-{retry-delay-seconds,poison-after-attempts}`, validated in their consuming beans (#185). Mutation-proven (rethrow instead of defer → four unit tests red). **Review round 1**: a drain stops after **one** deferral (continuing would walk the whole backlog during a systemic failure, drowning the poisoned signal and delaying recovery by the accumulated cooldowns); a failure during shutdown spends no attempt (#162); the #164 no-transaction guard is checked before the claim, so a wrapped drain reads as a wiring mistake rather than as poison data; a deferral matching no row is not reported; the ERROR names the threshold key; and the entity Javadoc's "keeps clear of #245" claim was corrected — the success path's whole-entity save still clobbers, now with four more columns, recorded as evidence on #245. No REST, gRPC, proto, DTO, S3-key or frontend change. See `docs/delta-client-v2-guide.md`, `docs/020-sql-generation-optimization.md`.
- adopt-path-side-effects: The loser of the SQL-generation unique claim stops reporting the winner's
  success as its own (issue #246, pre-existing, promoted out of the withdrawn findings inbox #242
  once #190/PR #236 made the race deterministic). Since #164 two workers can race
  `generateSqlForBatch` for one batch — `existsBySourceBatchId` runs before the S3 write and the
  INSERT after it, so both pass the guard and only `uk_sql_gen_source_batch` (V11) decides it.
  `persistOrAdoptExisting` already did the right durable thing (catch, delete **this** attempt's
  object, adopt the winner's row) but could not say which branch it returned through, so the loser
  ran the success path a second time: a second `SQL_GENERATION_COMPLETED` audit entry naming the key
  it had just deleted — the account sees two completed generations for one batch, one pointing at a
  dead object — and a second increment of `sql.generation.statements.*`, which describe the batch, so
  a raced batch was doubled on every dashboard. The generation was always the winner's; the lie was
  audit and metrics. **Make the branch visible rather than add an entry for it**: a private
  `ClaimOutcome(generation, adopted)`, and an adopted one returns early — no completion audit, no
  statement counters, one INFO. The ticket's alternative (an "adopted" audit entry) needs a new
  `PluginActionType`, i.e. stored data plus a `chk_plugin_audit_logs_action_type` migration, to say
  something the DoD asks to be silent about. The lost race is a counter instead, new
  **`sql.generation.claims.lost`**, registered at zero: *attempts that rendered and uploaded SQL for
  a batch another worker had already claimed* — wasted work, not a failure. **Review round 2
  corrected its operator guidance, the part worth keeping**: a steady rate is the ordinary state of a
  busy fleet (since #164 the claim's row lock is released by its own short transaction and
  `plugin_sql_at` is set only after the render, so overlapping drains pick the same global head
  deterministically and one always loses), so an alert on the first wording would have fired
  continuously against healthy operation — read it as a **waste rate** against completed generations;
  the durable claim that would stop the second render belongs to the queue, recorded on #243.
  `sql.generation.duration` and `sql.generation.semaphore.acquired` still move for both (both really
  rendered), and the loser's `SQL_GENERATION_STARTED` stands for the same reason — **its cost is
  documented rather than fixed**: this is now the only exit leaving a started entry with no terminal
  companion, so a raced batch reads as two "Generating SQL..." lines and one "SQL Generated", with
  `claims.lost` saying the unmatched line was a lost race rather than a crash; a terminal value of
  its own is a migration for a cosmetic asymmetry, filed as **#260**. Negative assertions are paired
  with a winner test that passes throughout (nothing else stops "never audited" being satisfied by a
  service that audits nothing) and both are mutation-proven. No migration (**V55 stays free**), no
  REST, gRPC, proto, DTO, configuration-key, cache, S3-key or frontend change; nothing renamed.
  See `docs/020-sql-generation-optimization.md`.
- absorbed-duplicates-marker: A ticket closed as absorbed carries the **`duplicate`** label (issue #230). Closing an issue folded into another auto-moves its card to `Done` via project 16's enabled `Item closed` workflow, so `Done` mixed a ticket closed by its own PR with one closed by somebody else's — eight such closes on 2026-08-19, four with the absorber still open, the sharpest #200 (`priority: high`, unfixed in production) in `Done` under a blocked #190, beside #143/#162/#204/#214 whose work really did land. A separate column was rejected because that same workflow overwrites it on every close (the workflows are readable via GraphQL, so this was checked rather than assumed) and because the columns are a state machine, not an outcome; "leave it in `Done`" is what the board already does. The label survives the auto-move, is one query (`gh issue list --state closed --label duplicate`), and was already triage's de-facto marker on #218/#229. **What it means was the real decision**: the durable fact *closed by another ticket's work* rather than "still unfixed" — the closer cannot know the second, and it decays (#200 labelled as unfixed on 19.08, #190 merged on 20.08) — so every absorbed close is labelled and a required closing comment names the absorber and its state. Backfilled as a **census, not #230's list**: review round 2 found six older folds unlabelled (#114→#112, #123/#124→#122, #160→#158, #163→#159, #176→#164) plus #241 under the still-open #239, so seventeen closes carry the label, three with the absorber open. Binds `/github-issue`, `/merge` and `/github-issue-runner`, and the label's description was rewritten to carry the decided meaning instead of GitHub's default. Review round 1 found the same misreading upstream: the follow-ups search rule told an agent a closed match is "almost always" stale, so a `duplicate`-closed ticket under an open absorber would have been read as shipped at the search step — that branch now names `duplicate` as the exception and the searches ask for labels; plus the absorbed close strips `status: *`, "do not move the card" became "do not move it elsewhere, but check it reached `Done`", and the dispatcher rule stopped covering closes that are not absorbed at all. Round 2 then found the invariant false (the census above), round 1's own label-aware search command a jq parse error, `/merge`'s trigger keyed on a literal (`folds #NNN`) that appears nowhere in this repository, the absorb-and-close step lacking any guard against closing a ticket somebody is currently working, and the dispatcher exclusion one case too wide. Docs and command files only.
- signed-nan-classification: `+NaN` and `-NaN` are classified `non_finite` and fold under the same
  identity as `NaN` (issue #238). Both places recognising PostgreSQL's non-finite spellings computed
  an **unsigned** form and then tested NaN against the **signed** one, so the two signed spellings
  fell through every non-finite branch. The cost was where that landed, not the fall-through:
  `BigDecimal` cannot parse the token, so `isMalformedDecimal` was true and the cell counted
  `delta.parquet.unrepresentable-decimals{reason=malformed}` — a series whose Javadoc defines it as
  "a client defect somebody has to fix", where the whole point of splitting it from `non_finite`
  (#215) was that the two want opposite responses from an operator; a signed NaN therefore paged
  someone to chase a bug that does not exist. Second consequence:
  `ChangelogFold.normalizeDecimal`, which canonicalises `nan`/`NaN` to `"NaN"` so one source row does
  not fold into two identities, returned the raw token for the signed spelling. PostgreSQL emits
  `NaN` unsigned, so a faithful round trip never reaches this — it is reachable because the token is
  whatever the client chose to send. One word in each of two places. **Deliberately not widened**:
  token classification only, not the destination-awareness #240 defers with three rounds of history
  as its warning. **Review corrected the justification, not the fix**: PostgreSQL rejects
  `'-NaN'::numeric`, so a signed NaN is evidence the *client* formats non-faithfully rather than a
  value the source held — still `non_finite`, since this pipeline cannot repair it. One pre-existing
  asymmetry it widens went to #240 rather than being fixed: `isNonFiniteToken` trims while
  `parseDecimal` is handed the raw token, so a padded *finite* token is written NULL and counted
  `malformed`. **Round 3 removed the duplication that was the defect** rather than its instance: the
  vocabulary lives once as package-private `ValueMapper.canonicalNonFinite`, with `ChangelogFold`
  calling it — two copies with nothing asserting they agree is how the identical slip came to exist
  in both — pinned by a test that also pins that the two infinities stay apart, which the shared
  canonicalisation must not collapse the way it deliberately collapses the NaN sign. Round 3 also
  caught this entry's own surfaces contradicting themselves: the guide called a signed NaN "a client
  to ask about" while **nothing** would tell an operator so (`malformed` no longer moves, `non_finite`
  is documented as nothing to repair, no log line prints the token) — the invisibility is deliberate
  and now stated in the guide and the counter's HELP. No REST, gRPC, proto, DTO, migration,
  configuration-key, metric-**name**, S3-key or frontend change. See
  `docs/delta-client-v2-guide.md` ("A value the column type cannot hold").
- retention-holds-pending-work: Changelog retention no longer deletes a segment whose plugin SQL or egress was never generated — pending work is not prunable, and both the hold-back and the one horizon that remains are visible (issue #212). A segment is the durable entry of two work queues (`plugin_sql_at`/`egress_at` NULL = owed), and `ChangelogRetentionService.prune` deleted it like any other once 20 younger below-checkpoint segments accumulated — the batch's SQL lost permanently, silently, capping #181's retry guarantee. Owner decision: skip a below-checkpoint segment with either marker NULL (`ChangelogSegment.isPendingPluginSql/isPendingEgress` own the semantics), count it on `delta.retention.segments.held-back{reason=pending_plugin_sql|pending_egress}` (registered at zero; only what the window would have pruned; census not rate; blind spot stated — prune runs only after a successful build) + one WARN per site per pass; window semantics unchanged. **Review round 1 + owner addendum**: "unbounded in time" was never true — `BatchRetentionService` (per-site `retentionDays`, 45d, no marker check) is recognized as the **deliberate outer horizon**, made observable via `delta.retention.segments.deleted-pending` + WARN per batch (admin batch delete logs, deliberately off the meter); #185 written in future tense everywhere. Three correctness fixes in-PR, all mutation-proven: (A1) the hold-back broke the `historyPruned` contiguity proxy — a gap can sit behind a retained head (reinit re-pends out of queue order), so a frame-gone site would silently refold a gapped history into a truncated checkpoint; `hasSeqGap` requires contiguity from seq 1. (A2) TOCTOU: a reinit re-NULLing `plugin_sql_at` between read and delete had its fresh row deleted, object first — now a single-statement conditional DELETE (`deleteByIdIfProcessed`), object only after the row delete succeeded, refused delete re-read and counted. (A3) the hold-back defeated #149's drain — a frame-gone site whose every segment sits at/below the pointer now drains under the unchanged `lossy_refold` tag (attempt per night, re-arm on FORCE, quiet once given up, `tables.given-up` standing); above-pointer segments keep the never-quiets contract. Efficiency: prune reads a 4-column projection + batched 1000-key `DeleteObjects` (#234 keeps the tx-boundary half); the build reads seq coverage and hydrates entities only above the seed; re-baseline reset is one bulk DELETE. Bucket C by the follow-ups rule: #243 (queue poison bounds), #244 (batch-parquet replay is a third segment consumer the predicate ignores — guarantee scoped to the two markers), #245 (marker clobber, no @Version). No REST, gRPC, proto, DTO, migration (V54 current, V55 free), configuration-key, S3-key or frontend change; both meter names new. See `docs/delta-client-v2-guide.md` ("Retention does not delete unprocessed work", Metrics). **Round 2 cut into round 1's own fixes**: the A3 drain silenced more than its justification named (with window 20 retention never emptied a quiet site's list even before #212, so a processed-window frame-gone site — a real recoverable data-loss state — would have gone quiet in five nights; the drain is scoped to a held-back pending segment existing below the pointer, `existsCommittedPendingBelowCheckpoint`, processed-only keeps never-quiets, mutation-proven); the coverage-read/entity-load split opened a race the old single read never had (an epoch-less deleter removing rows between them → frameless refold of a silently gapped history; contiguity re-verified on the list actually folded, thrown without counting — transient, one tick); the drain message was false on FORCE (#186 shows it verbatim as lastRebuildMessage; now pass-aware). Also: stray diff3 markers from the develop sync deleted from both journal files; the conditional DELETE's predicate pinned against the real SQL (pending, half-pending, processed); SdkClientException caught so an object-delete failure cannot roll the row deletes back after earlier chunks' objects were destroyed; deleted-pending counts only after the segment delete returned (phantom-loss pin); the re-baseline reset deletes exactly the ids whose keys it collected (`deleteByIdIn`) and batches its afterCommit object deletes; `findBySiteIdOrderByFirstSeq` (zero production callers) carries a do-not-re-adopt Javadoc; the census counting lives once; the informed-override's surface stated honestly (server WARN only — no REST change, deliberately).
- sql-generation-config-fail-fast: An out-of-range value anywhere in the `plugin.sql-generation.*` block fails the application context at startup, and the dead async generator is gone (issue #185, folding **#210**, sequenced after #190). **Fail fast over a WARN is an owner decision recorded on the ticket** — argued once in `docs/020-sql-generation-optimization.md` ("One caveat on 'unbounded retry is safe'"): a GKE rolling update keeps old replicas serving while the rollout goes red, the WARN channel is proven unread (#174), and the silent failures are the expensive ones (`800` disables the heap guard; a negative value is an endless retry loop (#181) ending in silent data loss once retention passes the pending segments (#212); clamping ruled out by the ticket). **All five keys, two consuming constructors** (round 1 caught three-of-five with docs claiming the block): `SqlGenerationService` — `heap-threshold-percent` ∈ [1..100], `max-concurrent` >= 1, `semaphore-timeout-seconds` >= 1; `DeltaSqlSweepWorker` — `delta-max-concurrent` >= 1 (0 crash-looped through `ArrayBlockingQueue`'s message-less IAE) and `delta-sweep-ms` >= 1 (0 was accepted and busy-looped the sweep); shared package-private `PluginConfigValidation`, deliberately not shared wider. **Heap floor 1, not the 0 first shipped** (round 1): a live JVM's ceiling-rounded reading is never 0, so `> 0` refuses everything exactly like `-1` — and 0-as-off collides with the deployment's own "0 disables" convention; 100 stays #174's off-switch, pinned by `SqlGenerationStreamingTest`. Round 1 also killed the copied "0 permits deadlock the semaphore" text (bounded `tryAcquire`: the real signature is 120 s timeouts retried for ever) and made the tests pin "but was N" literally (a bare "0" was satisfied by static text); the named-key promise is scoped to well-formed integers — a malformed value dies earlier in `@Value` conversion naming the constructor parameter. Both boundaries of every range are `@ParameterizedTest`s in the two consumers' test classes. **Part 2**: `generateSqlForBatchAsync` deleted — one grep hit in `src/` (the declaration), Javadoc described the removed reinit flow (`PluginHistoryService`'s "SQL generation no longer triggered for reinit" comment stays as the record), and as a correctly-qualified `@Async` site the #195 guard kept it alive while #161-inventory readers counted it. Round 1 swept the stale prose the deletion exposed: `docs/reinit.md` (async regeneration documented as live, `sqlGenerationTriggered: true` example — it is always `false`), the controller's 202 comment, `BackgroundConnectionDemandTest`'s classification comment, `AsyncExecutorQualifierTest`'s 15-of-18 counts (13 of 15 now), `PluginHistoryServiceTest`'s T017 name, `PLUGIN_ID`'s wrong Javadoc. No migration (**V55 stays free**), no REST, gRPC, proto, DTO, metric, S3-key, configuration-key-**name** or frontend change. See `docs/020-sql-generation-optimization.md`.

- shared-fixture-hygiene: The shared fixture now sweeps leftover rows that block `DELETE FROM sites`
  / `DELETE FROM accounts`, and rows that have no path back to the seed (issue #228, folding #229
  and #220; parent #226 closed what blocked `DELETE FROM batches`). Three axes: `batches.account_id`
  / `sites.account_id` (V3/V2, no cascade — `Batch.start` takes the ids independently);
  `device_authorizations` (V21, no cascade — the fixture had no statement, and
  `DeviceFlowSessionSupersedeContractTest` hand-deleted its own rows; that cleanup is dropped);
  and rows outside the seed identity predicates (`*.test.local`, `{uuid}_example.com`), which a
  general FK-by-relationship rule cannot reach. Widening `DELETE FROM sites` pulls those in, so
  every site-keyed statement above it widens in step. Same account-keyed sweep in the two
  per-class cleanups. Leftover-then-clear guards pin each shape. `RunOwnedScratch` calls the 5-arg
  `PropertyPlaceholderHelper` (null escape) instead of the `forRemoval` 4-arg constructor, same
  four semantics; `ParquetScratchTestProfileTest` still fails when a scratch key is dropped.
  Test-only — no production code, REST, gRPC, proto, DTO, **no migration (V55 stays free)**.
- notnull-decimal-snapshot: A non-finite or malformed decimal in a `NOT NULL` column no longer costs
  the table its checkpoint snapshot (issue #237, residue of #215). #215 writes the cell NULL and
  returns a tally; `toAvroSchema` still mapped a `NOT NULL` column to a REQUIRED Parquet field, so
  parquet-avro threw before the tally came back, `tables.unmaterialized{reason=parquet_failed}` never
  mentioned decimals, the snapshot key was detached and the row gave up after five nights (#149).
  Delta/completed-batch artifacts were already every-column-nullable. **Option 1**: every checkpoint
  column is a `[null, T]` union, sharing `nullableColumn` with `toDeltaAvroSchema` so the two cannot
  disagree again. Option 2 (union only decimals) fails a bare `numeric NOT NULL` (Avro STRING, still
  degraded to NULL). Option 3 (skip the row) would drop a folded `UPDATE` with no prior `INSERT`,
  which can legitimately lack a declared `NOT NULL` varchar. Constraint lives on the submitted
  schema, not on the Parquet field. Tests first, the two halves meeting for the first time; mutation
  by restoring the `nullable()` branch. Review r1 pinned `widenDecimalsToFit` keeping the union when
  a `NOT NULL` decimal both overflows and holds a NaN, trimmed the method Javadoc, and qualified the
  guide (`_op`/`_seq` stay required). No REST, gRPC, proto, DTO, migration, configuration-key,
  metric-name, S3-key or frontend change. See `docs/delta-client-v2-guide.md`.
- retire-sql-regeneration: The SQL regeneration path is gone — it never worked end to end (issue #190, folding #200: #190's #164 transaction refusal fired first, and behind it #200's `uk_sql_gen_source_batch` (V11) forbade the second row regeneration needed by design, so neither ticket was completable alone). Owner decision **Plan 2 — retire**, recorded on the ticket before implementation: `loadBatchDataForRegeneration` rejected segment-backed batches and required CSV `uploadedFiles`, which no batch has since 032, so even fixed the button served no live site; the superseded-history model had no readers and — since no regeneration ever completed — no rows; recovery already exists as **Delete + Generate** on the same SQL tab (manual `POST .../generate-sql` supports segment-backed batches) plus `reinit`. Deleted: `PluginHistoryService.regenerateSql` (and the service's `SqlGenerationService` dependency), both `/regenerate` endpoints, `RegenerateResultDto`, `SqlGenerationService.regenerateForBatch`/`doRegenerateForBatch`, `SqlGenerationPersistence.loadBatchDataForRegeneration`, the zero-caller `findActiveBySourceBatchId`, the three `logSqlRegeneration*` audit writers, and the Regenerate button/mutation/dialog on both frontend surfaces (`features/my-plugins`, `features/plugin-history` + `PluginHistoryWidget`). Kept deliberately: `superseded`/`superseded_by` (**no migration — V55 stays free**), `includeSuperseded`, and the `SQL_REGENERATION_*` enum values (stored-data values a historical audit row could carry). The unique stays #164's durable claim for the delta-SQL queue, now pinned by `SqlGenerationConcurrentClaimIntegrationTest`: two concurrent `generateSqlForBatch` calls for one batch against the real constraint, made deterministic by a spy barrier on `storeSqlFile`, both callers adopting one row and the loser's S3 object deleted; proven by mutation (catch removed → the loser throws). The #172 rollback-audit guard is rewired to `logSqlGenerationCompleted` rather than deleted — its invariant is the listener's, not regeneration's — and #172's supersede-vs-entry hazard on #190 is closed by the deletion itself: nothing publishes `SQL_REGENERATION_COMPLETED` any more. `/actuator/prometheus` loses `sql.regeneration.{duration,errors}`. The delete+generate caveat is documented where the recovery is described (a new row gets a new `created_at`, so a client whose `since` cursor **already passed** the batch receives its non-idempotent SQL a second time; an already-fetched batch takes `reinit`) — review round 1 corrected the Swagger lead that stated the inverse, added the missing caveat on the owner delete `@Operation`, and named the second limit: generate renders only records above the plugin's current delta baselines, so after a reinit an older batch renders nothing and the deleted SQL is unrecoverable through the UI. The same round hardened the concurrency test on six axes (scoped verifies + `clearInvocations`, backlog retired by one UPDATE, the persist→mark window closed by activating the plugin only after the mark, `max-concurrent=2` pinned, self-naming barrier failure, bounded `awaitTermination`), deleted `markAsSuperseded` and the admin "Show superseded" checkbox/badge, moved the `sql.generation.semaphore.queue.size` non-zero pin onto `generateSqlForBatch`, and traced one pre-existing finding to the findings inbox (#242): the adopt path's loser logs `SQL_GENERATION_COMPLETED` with its just-deleted `s3Key` and double-increments `sql.generation.statements.*`. No migration, gRPC, proto, configuration-key, S3-key or route change beyond the two removed REST routes. See `docs/bitbi-integration.md`, `docs/cr-bitbi-delta-sql.md`, `docs/020-sql-generation-optimization.md`.
- followup-declares-its-files: A follow-up ticket states what it will touch — files, Flyway migration or `specs/NNN-*` directory, and the open tickets in those same files (issue #216). The rule's first justification was false and review disproved it against this repository: a keyword search *does* return these tickets — #190 and #200 both open with "SQL regeneration" — and the real failure was that **nothing in the process asked anyone to run it**, the colliding pairs surfacing only because somebody read every open ticket in one sitting. Review corrected four things about the rule — the third line had no method (the prescribed search was the keyword one the rule itself calls insufficient, so it now reads bodies and answers "none found"), the dispatcher's step 2b still inferred where `CLAUDE.md` promised it would read, the requirement sat in the search step rather than the filing step, and the lead sentence scoped it to review findings when the mid-work finding is commoner — and one claim about this file: the PR argued against touching `AGENTS.md` because of "the pointer that already exists", which did not exist (`grep -c 'CLAUDE.md' AGENTS.md` was 0). A third round found the corrected justification had reached `CLAUDE.md` alone — the disproven claim still shipped verbatim here and in `/github-issue`, which is where an agent reads it at the moment of filing — and that `merge.md`, the fourth filing site, never carried the three lines at all. Docs and command files only.
- non-finite-decimal-null: A `NaN` or `+/-Infinity` in a `numeric` column is written as NULL and reported, instead of costing the table its delta file, its checkpoint snapshot and its Bit BI SQL (issue #215, from the PDE soak). PostgreSQL `numeric` holds all three and the extractor sends them as `decimal_value` tokens, where `new BigDecimal("Infinity")` threw. **The ticket's comment corrected its own scope and that is the part to keep**: `ValueMapper` has three independent consumers, so the reported "skipping the delta file" was the mildest symptom — `DeltaEgressService` skipped the file and still marked the segment egressed (lost, not retried), `CheckpointService` recorded `tables.unmaterialized{reason=parquet_failed}`, which spends a `materialize_attempts` and after `delta.checkpoint.max-materialize-attempts` nights gives the table up **permanently** (#149), and `DeltaSqlGenerationStrategy` threw into the SQL queue. Parquet DECIMAL is a scaled integer with no representation for any of the three, so the DoD's "land correctly in parquet" is unavailable and its "reject at ingest" would need a proto `ErrorCode` against a shipped client *and* make a legal PostgreSQL row unreplicable. The cell is stored NULL, loudly: one WARN per rendered table with a count (a line per cell would bury the log — this workload writes one every two seconds), per-cell DEBUG in the SQL path, and **`delta.parquet.unrepresentable-decimals{reason=non_finite|malformed}`** registered at zero. Read it as **cells, not rows or files** — the same source cell is counted again by each consumer that renders it. `isNonFiniteDecimal` is narrower than "toJava returned null" (a real NULL, an unset value and a *malformed* token all answer false), because those want different operator responses. **Not done, deliberately**: `NaN != NULL`, so soak #39's source-vs-server compare still will not match — making the value survive means widening the column's Avro type and changing the Parquet schema every consumer reads. Tests first, mutation-proven (four methods fail with `parseDecimal` throwing again). No REST, gRPC, proto, DTO, migration, configuration-key, S3-key or frontend change. See `docs/delta-client-v2-guide.md`. **Three review rounds changed what ships.** R1: two regressions this fix introduced — a degraded **key** column rendered `WHERE col = NULL` (never true, so a DELETE matched nothing and the mirror diverged silently, worse than the throw removed; skipped loudly now), and the guard was keyed on the **wire case**, so a `double_value` NaN still threw — "closing the mapper closes every path" was false. R2: the fix had a **larger blast radius than the bug** — `ChangelogFold.encode` parses decimal keys with a bare `new BigDecimal` *before* any Parquet writing, so a `NaN` key aborted the **whole site's** checkpoint build every night with the pointer and retention frozen; that guard stays. R2 also made the writers destination-aware (bare `numeric` → Avro STRING keeps the token, `double precision` → DOUBLE keeps NaN). R3: that rule had introduced **silent corruption** (a non-finite narrowed into a `bigint` wrote `0`, uncounted) and was **reverted** rather than patched a third time. Shipped rule is the simple one — NULL for every destination, Parquet and SQL agreeing; keeping the value where the column allows is deferred, with that history as its warning. Cost stated: `NaN != NULL` now holds for *every* column type, so soak #39 differs on more cells than the wide form would have left.
- error-toast-once: `setupErrorHandler()` replaces its own interceptor instead of stacking another one behind it, so one API failure produces one toast (issue #225, found by review round 3 on #211/#223). It was the **only** `apiClient.interceptors.*.use(...)` in the application that kept no handle on its registration — both siblings in `shared/api/interceptors.ts` store the id and `eject` it first, precisely because they are called more than once — while `App.tsx` calls all three from **one** `useEffect` keyed on `[isLoading, isAuthenticated, getAccessTokenSilently, logout]`, which re-runs at least twice as `isLoading` falls and `isAuthenticated` rises, with `getAccessTokenSilently` changing identity on top. The new test reproduces the reported count exactly: three registrations, **three** toasts for one 404. **Idempotent registration, not moving the call out of the effect** — the issue asked for that shape and the reason is worth writing down: the effect *must* re-run, since the token getter it installs closes over `isAuthenticated`, so what has to be safe is the registration and not its cadence. **Two consequences fall out of the same line.** The accumulation also scrambled the **order** of the response chain, which is not obvious from the symptom: axios ejects by nulling the slot and registers by appending, and `setupResponseInterceptor` re-registers its 401 handler on every run while the toast handler did not, so from the second run onwards the chain was `[toast#1, 401#2, toast#2]` — the stale toast interceptor running **ahead** of the live refresh handler; it is now always `[401, toast]`, the order `App.tsx` writes. And `initTokenRefresh`, which the issue asked to audit because it is registered from the same effect, needs **nothing**: it registers no interceptor at all, only assigns two module-scope callbacks, so a repeat call overwrites where this one accumulated — `token-refresh.ts` is deliberately untouched. **No test can start red against a property that already holds in one direction**, so the assertion was proven by mutation both ways: with the `eject` removed it reads three toasts, and with the freshly registered id ejected instead of the previous one — "one toast" satisfied by leaving no handler at all — two of the three tests go red. Frontend-only: no backend, REST, gRPC, proto, DTO, migration, configuration-key, metric, S3-key, route or `App.tsx` change, and no doc named this code (the "exactly one toast" claim in `docs/delta-client-v2-guide.md` is about the download pills, whose presign requests suppress the global toast, so it was true throughout and stays true). One side finding was recorded rather than folded in, and two review rounds widened it from one route to **four** — which is the part of this ticket most worth remembering, because it says what the fix does **not** buy. The handler speaks out of turn on every 401 path, and none of the four is about registration count: the `switch` has no `case 401`, so a 401 rejected without a refresh reaches `default:`; a *failed* refresh rejects with the **Auth0 error** rather than the original response, which carries no `.response` and is therefore read as a network failure; that same error carries no `.config` either, so **`suppressErrorToast` is lost** and a caller that deliberately renders its own taxonomy gets the global toast anyway; and a refresh that *succeeds* retries through `apiClient.request(...)`, which **re-enters the whole chain**, so a retry that fails too toasts on the inner request and again on the outer rejection. **The chain order is pinned by a test rather than asserted in prose** (review round 3, which found this entry recording a delivered consequence that nothing held): a 401 whose refresh repairs it must produce **no** toast, which is false the moment the two are registered the other way round — registration count cannot see that, only the two interceptors together can, so it is the one test in this file that wires `setupResponseInterceptor` beside this handler. Round 3 also added `clearErrorHandler()`, the counterpart of `interceptors.ts`'s `clearResponseInterceptor()`: ejecting by a remembered index is safe only while nobody resets the response chain, and a teardown calling `.clear()` restarts the ids at 0, after which a remembered id names whatever now sits in that slot. The second is the ugliest and the fourth is the one that bounds this ticket's claim: on the expired-refresh-token branch `interceptors.ts` stays deliberately silent so the logout redirect is quiet, and this handler fills that silence with "Network error. Please check your connection and try again." — a lie about the user's connection; while the fourth is **two identical toasts for one failure with a correctly registered interceptor**, which is why the PR title claims only that the stacking stops, not that one failure now toasts once. All four contradict the comments in this file asserting a 401 is never toasted here, so **those comments are corrected rather than left standing** (the `AbstractIntegrationTest` precedent of #197): the file enumerates the four routes and names the finding as the open decision, and the test-file header's `suppressErrorToast` claim is narrowed for the same reason. Not fixed here — different mechanisms (two interceptors and a re-entrant chain, not one interceptor registered twice) and what a failed refresh should say is a behaviour decision of its own.
- fixture-clears-by-batch: The suite's shared-database cleanups clear `changelog_segments` by the relationship the constraint actually uses, not only by `site_id` (issue #226, filed when `develop` went red on a change that could not have caused it). `test-data.sql` swept segments by `site_id` and then deleted `batches` by `site_id`, but the blocking constraint is `changelog_segments_batch_id_fkey`, on **`batch_id`**, and only `site_id` carries `ON DELETE CASCADE`. The two are the same relationship for a segment the application wrote and **different** ones for a segment a test wrote, since `ChangelogSegment.create(siteId, batchId, ...)` takes them independently — so a segment pairing a site the predicate misses with a batch the next statement deletes survived the sweep and blocked it, surfacing as a `ScriptStatementFailedException` inside `@Sql` in whichever class ran next: a fixture error reported against an innocent test, the #207 complaint one layer down. **Both** non-cascading references to `batches` are now swept by their own relationship — `changelog_segments.batch_id` and `account_plugins.baseline_batch_id` (`ON DELETE RESTRICT`, V25, the only other one) — in three cleanups (`test-data.sql`, `DeltaSessionLivenessIntegrationTest.cleanUpSeededData`, `BatchTerminalTransitionLockingIntegrationTest.tearDown`; the third seeds neither today and is fixed anyway). They sweep both relationships — the shape `uploaded_files` already uses two statements earlier. **The origin was established before the fix**, as the ticket asked: instrumenting the fixture over a full-suite run (one statement carrying its payload in a cast error, because `ScriptUtils` splits on `;` and cannot parse a `DO $$ … $$` block) caught segments of `store-02.example.com` pointing at `store-01`'s seeded batch — `DeltaSqlQueueRepositoryIntegrationTest.seedSegment`, one `BATCH` constant for both sites — fixed **at source** via `batchOf` so the batch follows the site, after which no mismatched row exists anywhere except the guard's deliberate one. Those rows also leaked into 51 other classes, the ticket's second mechanism, since `findNextPendingPluginSql` has no site predicate (#175). **Not concluded**: this is hardening over a proven mechanism, not a demonstrated fix for the observed reds. The captured mismatches sit between two `%.example.com` sites, which the old sweep already removed, and a backlog pass on the ticket established that the **fast gate cannot create the blocking row** (`build.gradle.kts` excludes `**/integration/**` by path; no class outside it persists a foreign-domain site) — yet the originally observed failure was in the fast gate, so its mechanism is still open, with a row committed by another connection between the two statements the candidate `OR batch_id IN (...)` would not cover. `TestDataFixtureCleanupContractTest` is the leftover-then-clear guard of #119/#159: it seeds the blocking row, runs the real script through `ResourceDatabasePopulator` (the splitter `@Sql` uses), and requires the row to be **gone** rather than the script merely to survive; it sits outside `**/integration/**` so the per-task gate runs it and removes its own account and site, which the fixture cannot reach. Verified red on `changelog_segments_batch_id_fkey`. Test-only — no production code, REST, gRPC, proto, DTO, migration, configuration-key, metric, S3-key or frontend change.
- first-checkpoint-state: A freshly ingested site stops reading as broken — the two surfaces that reported a scheduled wait as a failure now say what they are waiting for (issue #213, folding **#214**, both from the same PDE QA run). **The ticket's first task was to establish what the Upload History "File" column reads, and the answer is candidate 1**: it presigns the unified completed-batch artifact of 036 (`GET .../delta/batches/{batchId}/tables/{table}/parquet`), enqueued by `BatchParquetFinalizationService` on `BATCH_COMPLETED` — and since 029 a batch *is* a session, so a CONTINUOUS session holds its batch `IN_PROGRESS` for hours and there is **by design** nothing to link to for its whole life. Per-segment egress is not involved and has no defect here (`DeltaSessionCommitTransaction` wakes the worker on the commit itself; `delta.egress.sweep-ms` is only a backstop), so this and **#215** do not meet. The column showed a bare em dash, which reads as "the file is missing"; it now says **"After session"** with the reason on hover, and only while the session is `IN_PROGRESS` — nothing enqueues an artifact for a session that failed. **The lag surface is the same defect one level up**: `CheckpointScheduler.buildCheckpoints` (`delta.checkpoint.cron`, 02:00) is the only producer of checkpoints apart from a forced rebuild, but lag is `lastAppliedSeq − lastCheckpointSeq`, so against a pointer of **zero** every record a site has ever applied is backlog — the QA site read "Elevated — 1,155 records behind checkpoint" with an amber pill beside it in the site list. `lastCheckpointSeq == 0` is now a **state of its own** (`getSyncStatus` → `awaiting-first-checkpoint`), which is the canonical "no checkpoint" the backend already uses (initial row, wipe, re-baseline; `CheckpointService` applies the same test before seeding from a frame): a neutral chip, the count kept with the caption *records awaiting the first checkpoint*, and the lag track **replaced rather than recoloured** — its bands and its 1k/10k ticks are a scale of "how far behind", true of nothing here — by the moment the wait ends. That moment is the **only backend addition**: `nextCheckpointBuildAt` on `DeltaSyncStateResponseDto` (both projections — it is the deployment's schedule, not a diagnosis, and the owner is exactly the user staring at a site with no checkpoint, so #186's `lastRebuildMessage` reasoning does not apply), from a new `CheckpointScheduleService` that resolves the next occurrence in the JVM's own zone and shares **one constant** with the `@Scheduled` tick, so the promised hour cannot drift from the tick that keeps it (`-`, blank and — defensively — an unparseable cron all answer empty rather than throwing on a request path; the key is now declared in `application.yml` as `DELTA_CHECKPOINT_CRON`, name and default unchanged). On the frontend the field is `z.string().nullable().optional().default(null)`, the 023-r3/#186 precedent: this payload drives the whole Delta Sync tab and must degrade rather than fail the parse. **Three limits are deliberate.** *Stalled still wins* — a client silent for a day is more actionable and independent of whether a checkpoint exists. *A site with nothing applied is not in this state at all* (review r1): an all-zero row is what a wipe leaves and what `requestRebaseline` creates for a client that never connected, and it is on **neither** of the scheduler's work lists, so the promised build is one nothing keeps. And the state says *no checkpoint exists*, not *the build is healthy*: it **cannot age itself out**, since no persisted fact says how long a site has waited (`site_sync_state` has no creation timestamp and a whole-site abort leaves no `checkpoints` row), and review's proposed bound by lag magnitude is **declined with reasons** — a first FULL_SNAPSHOT is unbounded, so it would report the largest sites as critical on day one, the defect itself. Instead both surfaces keep the count (`No checkpoint · 1.2k` in the list) and the card names the build the state should not outlive ("Still missing a day later? The build is not completing" — a day, because the sweep walks sites serially and a build deferred behind the #178 fold budget is a designed miss); separating the two payloads needs persisted state and a migration, filed as **#224**, with the durable alarm staying `delta.checkpoint.builds.aborted`, `delta.checkpoint.tables.given-up` and `delta.seq.lag`. **The ticket's second shape — building a checkpoint when a site's first snapshot commits — was weighed and rejected**: it moves a whole-site fold onto the commit path the nightly cron exists to keep clear, behind the fold budget (#152/#178) and the scratch budget (#150), i.e. the region #193 is parked on. Nothing here was losing or corrupting data — both halves are reporting — so `priority: high` was dropped to `priority: medium`. No migration (V54 still last applied, V55 free), no gRPC, proto, metric, cache, configuration-key, S3-key or route change. See `docs/delta-client-v2-guide.md` ("A site whose first checkpoint is not due yet").
- device-verify-expired-card: An expired browser verification reaches its dedicated **Code Expired** recovery card instead of being indistinguishable from an unknown code (issue #219). `DeviceAuthorizationService` already threw separate expired and not-found exceptions, but `DeviceAuthorizationController` converted both into 404, so the card the page already had was unreachable. The GET lookup keeps 404 for an absent authorization and answers **410 Gone** for expired; `DeviceVerifyPage` maps only 410 to `expired`, and every other status keeps the existing error card. The uncalled `denyAuthorizationDelete` export is deleted rather than leaving a second denial path beside the used POST action. **Review then found the card still unreachable by the likelier route**: the approve action kept mapping the same exception to 404, and the confirm card does not poll (`useVerifyInfo` has `retry: false`, `staleTime` 30 s, no `refetchInterval`), so a code valid on load and expired while the card sat open produced "Failed to authorize device. Please try again." — a retry that can never succeed. `POST /api/v1/device/verify` answers 410 too, and both action handlers route it to the same state through one `isExpiredResponse` predicate shared with the lookup. The `DELETE` denial is deliberately untouched: `deny` does not test expiry, so it cannot raise the condition, and its OpenAPI text stopped claiming otherwise. Two smaller ones: the 404 message dropped "or expired" — with expiry at 410 a 404 really is an unknown code, and since #211 that string is the *only* report — and the new `410` annotations no longer declare an `ErrorResponseDto` body the bodyless `.build()` responses never send. No migration, gRPC, proto, DTO, configuration-key, metric, S3-key, route-path or TanStack Query key change. See `docs/cr-device-verify-expired-card.md` and `docs/device-flow-client-guide.md`.
- device-verify-false-toast: The only error signal on the device authorization path stopped being wrong, and the direct URL the client prints works again (issue #211, two frontend defects in one flow). **The toast is an off-by-one, not a race.** A `user_code` is eight characters rendered as `XXXX-XXXX`, so the formatted value is nine long — but `DeviceVerifyPage` fired its lookup at `userCode.length >= 8`, the keystroke *before* last. Typing `M9Q2-4AML` asked the backend about `M9Q2-4AM`, which cannot exist; the 404 reached the global axios interceptor as "Resource not found.", and the ninth character started a second lookup under a **new query key**, so the page's own error branch never saw the failure and the flow went on to create the site — a transient toast over a verification that succeeds. Invisible to a paste (one lookup, the complete code), which is why the existing page test, written with `userEvent.paste`, could not see it. The threshold now lives in one place (`features/device-auth/model/userCode.ts`), shared by the query's `enabled`, the Continue button, the field's `maxLength` and the hook's own duplicate `>= 8`. Suppressing the 404 class was **rejected** as the fix and taken as belt-and-braces: the page renders a message per status already, so the interceptor was a duplicate for every genuine failure and the only report for a superseded one — `getVerifyInfo` opts out via the existing `suppressErrorToast` flag (the `deltaSyncApi` precedent), one request rather than a status class. **The second defect is the login redirect, and it is what forced the typing.** `?code=` was stripped on load. TanStack Router was ruled out by experiment (it keeps unvalidated search params and leaves the href alone); the mechanism is Auth0: `cacheLocation="memory"` means every cold load of a protected route starts unauthenticated, the guard calls `loginWithRedirect`, an SSO session makes the round trip invisible, and `onRedirectCallback` restores the address bar from `appState.returnTo` via `history.replaceState` — patched by `@tanstack/history`, so the router follows it. `returnTo` was `window.location.pathname`. `currentReturnTo()` (`shared/lib/auth/returnTo.ts`) is path + search + hash, used by both guards and `useAuth.signinRedirect`, root-relative by construction, fixing deep links with query parameters for **every** protected route. The **Try Again** button on the authentication-error screen (`App.tsx`) uses `retryReturnTo()`, which answers `/` for a callback URL: that screen is reached after a failed `handleRedirectCallback`, so it renders *at* the callback URL with Auth0's parameters still on it, and returning there would write a consumed `code`/`state` back for the SDK to re-read as a fresh callback — the test is the SDK's own `hasAuthParams` (`state` beside a `code` or `error`), and the missing `state` keeps `/device-verify?code=…` on the preserved side. Suppressing the toast also forced the page's wording to grow up, user-visible for every status but 400: `describeVerifyFailure` (`model/verifyError.ts`) splits no-response / 400 / 403 / 404 / everything else, because the old fallback called a network outage and a 500 a bad code. The page also normalizes the URL code (`?code=m9q24aml` → `M9Q2-4AML`), since it is pasted by hand, and an *incomplete* URL code now pre-fills the input state instead of going straight to a confirmation card the lookup cannot fill — which rendered neither details nor spinner, i.e. a blank page. Three existing tests pinned the old path-only `returnTo` and were rewritten. Frontend only — no REST, gRPC, proto, DTO, migration, configuration-key, metric, S3-key, route-path or TanStack Query key change. See `docs/device-flow-client-guide.md`.
- test-jvm-heap-ceiling: The test JVM has a heap ceiling and an allocation failure in it names itself (issue #207, found by the `/github-issue-runner` dispatcher on a `develop` pipeline that went red on a change which could not have caused it). `tasks.withType<Test>` declared `useJUnitPlatform()` and nothing else, so every test JVM took Gradle's **512 MB** default while CI runs the whole suite in one of them (~2470 tests, 444 classes, **24 cached Spring contexts** alive at once) — the margin was whatever the runner left, and since an `OutOfMemoryError` is an ordinary `Throwable` it unwound into whichever caller was on the stack, arriving as a `BeanCreationException` of a contract test that allocates nothing (a retry in the same job named two *different* tests). **Measured, not chosen**: `./gradlew test -PtestHeapLog` (the opt-in `-Xlog:gc` this ticket adds, one file per `Test` task under `build/reports/test-heap/`) at a generous 3 GiB never let G1 expand past **1014 MB**, with **801 MB** the highest occupancy after a collection and 965 MB before one — so 1 GiB is the cliff and 512 MB was under it; `maxHeapSize = "2g"`, agreed range 1.5–4 GiB, the upper bound being the 16 GB runner shared with three service containers, the Gradle JVM and Testcontainers rather than the suite. **One JVM deliberately, no `forkEvery`**: it would bound the accumulation by discarding the Spring `TestContext` cache, which is what makes 444 classes affordable, and this accumulation is bounded already — one context per distinct configuration, a property of the classes not of the test count. `maxParallelForks` stays 1 for an unrelated reason: the suite shares one PostgreSQL database across every context (`test-data.sql`, the global delta-SQL queue of #175, the lock waits #197 had to bound). The self-naming half is `-XX:+ExitOnOutOfMemoryError` plus `-XX:+HeapDumpOnOutOfMemoryError` into `build/reports/test-oom`, verified by forcing the suite to 96 MB: the build prints the OOM, the dump path and `Terminating due to java.lang.OutOfMemoryError`, then fails as `Process 'Gradle Test Executor 4' finished with non-zero exit value 3` — no test named, because no test was at fault; the dump is deliberately not a CI artifact (up to two gigabytes). Three guards: `TestJvmHeapCeilingTest` (declared **exactly once** and inside `tasks.withType<Test>`, since a second declaration on a narrower task leaves its sibling on the default; inside the range; both flags; and `Runtime.maxMemory()` proving Gradle really launched this JVM with it, with only the floor required outside Gradle — the `RunOwnedScratch` fallback), `TestJvmOutOfMemoryExitTest` (three 32 MB **child** JVMs: with the flag a real failure exits 3, names the error and writes a dump; without it the identical child catches it and exits 0, which is the swallow being removed; and with the flag a `throw new OutOfMemoryError(...)` from ordinary code stays catchable — the property that keeps `BatchParquetFinalizationIntegrationTest`'s Mockito stub working), and `TestJvmHeapTest` over synthetic build scripts (`"2 GiB"` refused by name rather than read as two bytes, a flag named only in a comment not counted, an unbalanced brace inside a literal not ending the block, every declaration reported rather than the first). `RunOwnedScratch.projectRoot()` becomes public so the reader locates `build.gradle.kts` the same way. **Review hardened the guard, not the value, and its own coverage was the finding that mattered**: `TestJvmHeapCeilingTest` sits under `config/` while `integrationTest` includes `**/integration/**` alone, so a `-Xmx` added to that task's `jvmArgs` left every assertion green while the Testcontainers suite ran on 512 MB — #207's defect in the worst place for it. Closed twice, both mutation-proven: a static check refusing **any** `-Xmx` in the build script, and a twin in the `integration` package reading `Runtime.maxMemory()` of the JVM that task is actually given. Round 1 replaced the reader with a Kotlin lexer — `"…${f("x")}…"` paired the nested literal's opening quote with the outer one, so an unpaired brace ran the block match past its closing brace and a `//` inside a literal blanked its line, declaration included; `build.gradle.kts` had that shape three times and only re-balanced by luck. Three smaller ones: `runChild` read the child's output to EOF before `waitFor`, making the deadline unreachable (the #197 hang, inside the class about naming failures); `parseSize` let the multiplication overflow, so `"17179869186g"` wrapped to exactly 2 GiB and passed everything (`Math.multiplyExact`), and `"2 g"` was read as 2 GiB though the JVM refuses it; and the IDE message told a developer to pass `-Xmx1536 MiB`. One was answered in prose: the flag fires for every VM-raised OOME, so `unable to create native thread` and `Metaspace` end the worker too and raising the ceiling is the wrong remedy for them — documented in the build comment and `README.md`. `.github/workflows/ci-cd.yml` is untouched on purpose — the ceiling belongs in the build file, where it applies locally as well as in CI, which is the ticket's own point that the defect was invisible on a developer's machine. No production code, REST, gRPC, proto, DTO, migration, configuration-key, metric, S3-key or frontend change. See `README.md` ("The test JVM").
- memory-abort-visible: A memory-pressure abort is a refusal that says so, not an empty `Optional` no caller could tell from "this batch produced no changes" (issue #181, found working #174). `generateSqlContent` returned `null` — also the legitimate answer for an empty diff and for a baseline batch — and both call sites read it the worst possible way: `DeltaSqlQueueService.processNextPending` ran `markPluginSqlProcessed()`, **consuming** the segment and losing the batch's SQL for good (the comment there has always stated the contract: "throws on failure → mark is skipped → segment stays pending for the sweep", and the abort was the one failure that did not throw), while `doRegenerateForBatch` persisted a `-- No changes detected` artifact and `PluginHistoryService` then superseded the original — the admin recovery path destroying a good generation and reporting success. Now `MemoryPressureAbortedException` (a `SqlGenerationException` subclass) is thrown where the `null` was, so every consequence falls out of existing paths: the mark is skipped, `markAsSuperseded` is never reached, both `catch (RuntimeException)` blocks write a `SQL_GENERATION_FAILED` / `SQL_REGENERATION_FAILED` audit entry **naming the batch** (visible on `GET /api/v1/account/plugins/{pluginId}/logs`), and the two manual-generation endpoints answer **500 quoting the refusal** instead of 200 "skipped". The regeneration half fixes a path **#190 currently blocks**, because the hazard returns when #190 lands. Three reporting decisions from review, all one direction — a refusal is not a broken generation: kept **off** `sql.generation.errors` / `sql.regeneration.errors` and logged as a **single WARN** at the raise site, since an ERROR-rate alert means the same thing as those series (#162's rule; round 2 caught that the first fix left the ERROR *and* added a WARN); refused **before** the `SQL_GENERATION_STARTED` entry, so one audit row per attempt instead of a pair; and the message names neither the heap reading nor the config key — both stay in the log line — since it reaches the owner's 500 body and an account-visible `errorMessage` (#186 r1 precedent), and round 2 dropped its promise of an automatic retry, which is false for both manual routes. `sql.generation.aborted.memory_pressure` keeps its name but now counts **refusals, not batches lost**. Retrying is safe because the check is a pre-flight on the **pod's heap**, not on the batch — the opposite of the deterministic Parquet ceilings — and cannot spin: the throw ends the whole drain, so there is one refused attempt per **wake**, which is once per `BATCH_COMPLETED` across the fleet and not only per `plugin.sql-generation.delta-sweep-ms` tick. The unbounded retry assumes a sane threshold, still unvalidated (**#185**): a mistyped value now stalls the queue where it used to drop SQL silently — and "recoverable" has a horizon, since `ChangelogRetentionService.prune` deletes below-checkpoint segments without regard for `plugin_sql_at IS NULL` (pre-existing, filed as **#212**). Review also filed **#210** (`generateSqlForBatchAsync` has no callers). No controller/DTO change (a dedicated 503 would collide with #190). `DeltaSqlQueueMemoryPressureTest` wires the **real** service behind the queue, since the existing mock-based `shouldLeavePendingOnFailure` could never pin that the abort *is* a throw; all five assertions proven red by mutation. No gRPC, proto, DTO, migration, configuration-key, metric-name, S3-key or frontend change. See `docs/020-sql-generation-optimization.md`.
- test-lock-wait-bound: A statement of the integration suite that waits on a lock now fails and names itself instead of stopping the run (issue #197, the residual behind #159 and #175). Every cached Spring context keeps its background workers alive against the one shared PostgreSQL database, so the class under test can wait on a lock a sibling context holds — `@Sql("/test-data.sql")` deleting the `%.example.com` rows, a `clearPluginSqlGenerations` delete, the delta-SQL queue's claim — and PostgreSQL's default `lock_timeout` is **0**, wait for ever: the JUnit thread never returns, CI kills the job after its own much longer timeout, and no test is named. `spring.datasource.hikari.connection-init-sql: SET lock_timeout = '10s'` in `src/test/resources/application-test.yml` is the whole of it; the blocked statement is then aborted by the server with SQLSTATE **55P03** and "canceling statement due to lock timeout", which names the cause as well as the test. **Database-side rather than a JUnit `@Timeout`**, the first of the ticket's three candidates: a plain `@Timeout` is only checked after the method returns, so a hung method still hangs, and a preemptive one abandons a thread parked in the driver while it still holds a pooled connection. **`statement_timeout` is deliberately not set** — it would bound legitimate work (these queries scan rows accumulated across the whole run) and bounds none of the hangs that are not statements, so it buys flakes rather than the failure this is about. **The 30 s is measured against the suite's own deliberate waits, not against its slowest statement**, since `lock_timeout` bounds waiting for a lock and never holding one — and against the longest wait the suite *declares* rather than the longest one observed: `BatchParquetQueueServiceIntegrationTest` leaves an `UPDATE` on an operator's row lock and releases it only after an awaitility poll budgeted at **10 s**, which resolves in milliseconds on an idle machine and would have failed a healthy test on a loaded one; the fixed 1.5 s holds in `SiteHistoryWipeIntegrationTest` and `DeltaRebaselineIntegrationTest` are the easy ones. Two guards, the #187 shape: `LockWaitBoundTestProfileTest` holds the key on the fast gate, and `DatabaseLockWaitBoundIntegrationTest` holds what a **pooled** connection actually carries (a file can only show what was declared) and produces a genuinely blocked statement, requiring it to be aborted with 55P03 while the holder is still holding. They share `LockWaitBound` — one parser and the agreed 15 s–60 s range — rather than each carrying its own idea of a sane bound, the `RunOwnedScratch` precedent. The probe blocks on an **advisory** lock rather than on a row: `lock_timeout` is one GUC over the whole lock manager (PostgreSQL applies it to "a table, index, row, or other database object" alike, and nothing configures the kinds separately), so an advisory lock proves the bound for the row locks the ticket is about, while a literal key is the one lock in this shared database that no other class and no background worker can be holding — the probe cannot become the hazard it tests for, and it leaves no row behind for the next class to count. Its own wait is bounded as well (the future is read with the bound plus a margin, and the statement cancelled before the failure is reported), so a regression fails the guard instead of hanging the run the guard is about. Two comments that stated the opposite are corrected rather than left standing (`AbstractIntegrationTest.clearPluginSqlGenerations`, `BitBiDeltaSqlIntegrationTest.drainQueue`). **Review round 1 corrected the guards, not the bound**, and two of the five are worth remembering. The parser read the *first* `lock_timeout` in the init statement while PostgreSQL applies the last one of a multi-statement string, so `SET lock_timeout = '10s'; RESET lock_timeout` passed the fast gate while every pooled connection waited for ever — the exact false green the guard exists to prevent, now red under mutation (`LockWaitBoundTest`), with `RESET` and `TO DEFAULT` read as the zero they restore and an unrecognised unit failing by name instead of silently meaning milliseconds (`'30000us'` is 30 ms and used to read as 30 s). And the probe's bounded wait started at submit time rather than when the blocked statement existed: the holder pins one of the profile's four connections and Hikari waits 30 s for one, longer than the budget for the abort, so a momentarily busy pool would have been reported as “the profile does not bound a lock wait”. Two smaller ones: the English message assertion was dropped for the locale-independent 55P03 it duplicated, and a holder that failed before taking the lock no longer has its exception swallowed by the `Future`. **Round 2** closed the same hole one spelling wider and one symmetry short. The last-wins rule only recognised `SET` and `RESET lock_timeout`, so `RESET ALL` — which never names the GUC — and `set_config('lock_timeout', '0', false)` still read as the assignment before them; both are matched now (and `set_config` is read as a bound when it sets one), pinned by mutation. The probe's own failure was swallowed where the holder's had just been fixed: the task returns its throwable rather than throwing it, so a pool that could not hand out a connection — four of them, one pinned by the holder — was reported two minutes later as an unbounded lock wait; it is now reported as itself. And the floor message said “at or below” for an assertion that accepts the floor exactly. **Round 3** moved the value, which is the finding worth keeping: the derivation named the 1.5 s holds as the longest deliberate wait and had missed the 10 s awaitility budget above, so the shipped 10 s had **zero** margin over a test that blocks an `UPDATE` on purpose — 30 s now, with `MIN` raised to 15 s so the floor is the declared budget rather than the observed one. Three more on the reader, all the same class of hole as round 2's: `SET LOCAL lock_timeout` and `set_config(..., true)` are transaction-scoped and are undone by the commit Hikari makes after the init SQL, so they leave a pooled session exactly as unbounded as no statement at all while reading as the bound they name; `DISCARD ALL` joins `RESET ALL` as an undoing that never names the GUC; a digit run no `Duration` can hold now fails as this guard rather than as a raw `NumberFormatException`; and the static guard's missing-key message no longer arrives as the string "null" read as a malformed statement. Test-only — no production code, REST, gRPC, DTO, migration, production configuration-key, metric, S3-key or frontend change.
- async-executor-guard: Every `@Async` in `src/main/java` names the executor it runs on, and a newcomer that does not fails the build (issue #195, raised reviewing #194/#165). `AsyncConfiguration`'s Javadoc had stated the fact — every `@Async` site is an `@Async("pluginExecutor")` method in the plugin package — and **nothing kept it true**. The two ways it can stop being true are both invisible until production: an unqualified `@Async` falls through to `AsyncExecutionAspectSupport`'s default resolution, and since `TaskExecutionAutoConfiguration#applicationTaskExecutor` is `@ConditionalOnMissingBean(Executor.class)` and this application declares several, Boot's bounded pool **backs off** — so the live fallback is a `SimpleAsyncTaskExecutor` with a **new thread per invocation and no ceiling**; and a qualifier naming no bean is resolved lazily and throws on the **first invocation** of the method, not at startup. The first is exactly the shape `BackgroundConnectionDemandTest` (#161) exists to keep out and is invisible to **all three** of its discovery routes — not a `@Bean`, not a `max-concurrent` key, not a `new ThreadPoolTaskExecutor(...)` — which is why the guard belongs on the annotation rather than in that inventory. `AsyncExecutorQualifierTest` scans **two ways, because neither reaches everything**: `src/main/java` as text with comments stripped (total over the code this repository owns — nothing has to be concrete, independent or component-scannable, and the configuration classes carry a good deal of prose about this very rule, hence the stripping), and the loaded production classes through `MergedAnnotations` (the only way to resolve a value that is not a string literal, and the only way to see an `@Async` arriving through a meta-annotation; type-level as well as per-method, since a type-level one is the same defect at a larger radius). Every site either finds goes through both assertions, and a third test fails when the two stop agreeing on **which files** carry an `@Async` — a scan that has gone blind is otherwise indistinguishable from a clean application. The names are resolved against `BackgroundConnectionDemandTest.scanExecutorBeans()` itself (made package-private for it, the `ScheduledTaskInventoryTest.scanScheduledMethods()` precedent), so the set an `@Async` may name and the set the connection pool is sized against cannot drift apart: an executor visible to one and not the other is the gap both classes exist to close. That equality also asserts the **premise** rather than leaving it as prose — with no `Executor` bean declared, Boot's pool would no longer back off and the unbounded fallback would not be the live branch. **No test can start red against a property that already holds**, so it was proven by mutation, one per assertion: a bare `@Async` on `PluginEventDispatcher` (the unnamed check), `@Async("comparisonExecutor")` — the bean #165 deleted — (the declared-bean check), and an `@Async` on the `Plugin` **interface**, which `ClassPathScanningCandidateComponentProvider` will not reach (the drift check). The parser is asserted directly as well, over synthetic sources: bare, `@Async("")`, `@Async(value = "…")`, the fully qualified form, an expression argument (named but not evaluable from text — the annotation scan resolves it, which is why a site is read twice), `{@code @Async}` in Javadoc, and a method whose own parameter list must not be read as the qualifier. Test-only — no production code beyond the `AsyncConfiguration` Javadoc, and no REST, gRPC, proto, DTO, migration, configuration-key, metric, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("The connection pool is smaller than the threads that can ask it for a connection"). **Review found five blind spots in the guard itself, and two of them mattered.** The scans were keyed by the class the reflection scan *reached* a site through, but `getAllDeclaredMethods` walks the hierarchy, so an `@Async` on a superclass was attributed to every concrete subclass's file — correct, properly-qualified code failing the drift check, with a message blaming a meta-annotation; a site is now attributed to the annotation's own source (`MergedAnnotation.getSource()`), de-duplicated by method signature, with bridge and synthetic methods skipped. And the comment stripper was the copied regex (`/\*.*?\*/|//[^\n]*`), which fires **inside string literals**: `"/api/v1/device/**"` opens a phantom block comment that runs to the next `*/`, deleting **2088 characters — 40 lines — of real code** in `SecurityConfiguration` alone, so the text scan's claim to be total over the source was false. It is now a character scanner that copies string, character and text-block literals verbatim (the literals are kept rather than blanked, because the qualifier being read *is* a string literal), and **`BackgroundConnectionDemandTest` shares it** rather than keeping the broken twin — where the same hole would hide a pool construction from a scan whose whole job is to find what nobody declared. The Javadoc explaining that fix had to be rewritten too: written with `\u002a` escapes it closed its own comment, since Java resolves unicode escapes before it lexes. Three smaller ones: the two scans are compared **site by site per file** rather than by file key, because one file holds 15 of the application's 18 sites and a stripper accident there could have hidden fourteen with every assertion green; `TaskScheduler`-typed beans are excluded from the names an `@Async` may use (`@Async("taskScheduler")` passed both assertions and would park blocking async work on the pool whose size is derived over the `@Scheduled` inventory alone, postponing the fixed-delay sweeps #146 sized it for); and a duplicate executor bean name is its own failure rather than a silently dropped map entry reported as scan drift. The mutation set moved with the design: the interface probe now **passes**, because a default method is reached through its implementors and attributed to the interface's own file — the honest blind spot is a carrier the classpath scan cannot reach at all (an abstract class with no concrete subclass), which is what the drift check is now pinned against. **Round 2** was five more findings, all about the guard firing on *correct* code rather than missing anything, and one about what it costs. The stripper keeps literals verbatim (it must — the qualifier is one), so an `@Async` named in a log line or an exception message counted as a site; the kept literals are now **masked**, and a match beginning inside one is skipped. A `@Qualifier` on an executor `@Bean` is now a name an `@Async` may use, because that is what `BeanFactoryAnnotationUtils` resolves against. Executor beans are de-duplicated by method signature before the name-clash check, so a `@Bean` inherited from a base `@Configuration` — which `getAllDeclaredMethods` reports once per subclass — is not read as two beans clashing over one name, while the set compared with the connection audit keeps one entry per scanned type because that is what the audit itself produces. The assertion messages are suppliers and the classpath scan is memoized: the green path ran five ASM scans plus a `Class.forName` over every production class, on a gate that fires on every commit. And the case the class's own Javadoc names as the reason the annotation scan exists would have **failed** it: a meta-annotated `@Async` has its qualifier written in the annotation's own file, which the classpath scan skips because an annotation type is an interface, while the methods carrying the meta-annotation have no qualifier written on them at all — two files, one count each, so the site-by-site comparison could not have matched. Those sites are now excluded from the *comparison* and still required to name a declared executor by both assertions, verified with a probe annotation in each direction. The exclusion is stated in the failure message, so the two shapes only one scan can see by construction are visible where someone would otherwise be tempted to silence the check.
- rebuild-outcome: A forced checkpoint rebuild says what it did (issue #186). `rebuild_requested` was the whole record of an operator's click — raised by `POST .../delta/checkpoints/rebuild`, released when the attempt settled — and **three of the four settling endings ran nothing at all** (the build threw; S3 would not say whether the seed frame is there, #157; another build held the fold budget past `delta.checkpoint.fold-wait-seconds`, #178). All four looked identical from outside the pod: the "Rebuild queued" chip vanished, the checkpoints did not change, and the advice — click again — lived in a log the operator cannot read. **Holding the flag is not the fix** and was rejected twice (#157 r2, #178): nothing re-drives a held flag (the tick calls `buildCheckpoint`, never `rebuildFromFrame`) and `requestRebuild` short-circuits while it is set. V54 adds nullable `site_sync_state.last_rebuild_outcome` / `_outcome_at` / `_message`; `CheckpointRebuildOutcome` is `COMPLETED | FAILED | FRAME_UNAVAILABLE | DEFERRED | DISCARDED | NOTHING_TO_REBUILD`, with an executor rejection folded into `FAILED` quoting the refusal (same remedy). Four properties: releasing the flag and writing the verdict are **one write**; the **shutdown ending writes nothing and keeps the flag** (#162 — it has not finished, and `resumePendingRebuilds()` re-drives it); while the flag is up the verdict describes the *previous* attempt, so the UI gives the queued chip precedence; and the verdict **lives exactly as long as the checkpoints it describes** — `resetForWipe` and `resetForRebaseline` both drop it (both delete every `checkpoints` row, #142), while the flag stays a separate question the re-baseline does not answer. The message for `FAILED` is the failure's own text prefixed with the exception's simple name (many carry none); for `FRAME_UNAVAILABLE` and `DEFERRED` it keeps the exception's diagnosis and **replaces its advice**, since both are worded for `CheckpointScheduler` and end by promising that the next tick tries again — false here, where only another click retries. Truncated to 1000 chars **in the entity**, because a value wider than the column throws at flush and would lose the verdict entirely. `DeltaSyncStateService.clearRebuildRequested` is gone — there is no way left to release the flag without saying why. Additive DTO change: outcome and timestamp on both sync-state projections, `lastRebuildMessage` on the **admin** one only (`forAdmin`/`forOwner` replace `fromEntity`), since for `FAILED` it is the exception's own text; on the frontend the field is `z.string()`, not `z.enum`, on the `deltaSegmentSchema.mode` precedent — a value added on the server must degrade to an unrecognised chip rather than blank the Delta Sync tab. No gRPC, proto, configuration-key, metric, S3-key or route change. See `docs/delta-client-v2-guide.md` ("A forced rebuild says what it did"). **Review round 2** found this ticket's own property violated: `CheckpointService` swallowed a build discarded by a wipe or re-baseline (#136/#142) and a forced rebuild of a site with neither frame nor segments into an empty fold, and `runRebuild` wrote `COMPLETED` for both — a green "Rebuilt" chip over a rebuild that published nothing, and in the discard case the verdict lands *after* the reset's `clearRebuildOutcome()` and sticks. Both are thrown now (`BuildDiscardedException`, `NothingToRebuildException`), the third and fourth application of #157/#162's rule; `CheckpointScheduler` catches the discard at INFO, and `NothingToRebuildException` is thrown **only on the forced pass**, since for the nightly tick that state is a routine quiet visit. **Review round 1**: `lastRebuildMessage` moved to the **admin projection only** (`forAdmin`/`forOwner` replace `fromEntity`) — for `FAILED` it is the exception's own text, so a `PSQLException` naming a constraint or an S3 error naming the bucket would have been readable by a tenant user, who cannot request a rebuild anyway; `DEFERRED` gained a second text, since `waitWasSpent()` is false for a non-blocking probe and a bare interrupt and neither may prescribe raising `delta.checkpoint.fold-wait-seconds`; the queue refusal **quotes the refusal** rather than asserting "queue was full" (#171 — `RejectedExecutionException` also means "executor shutting down"); the "travels with the flag" rule was wrong for `resetForRebaseline`, which deletes every `checkpoints` row (#142) and so now drops the verdict as the wipe does, while leaving the flag alone; and on the UI a verdict is muted once `lastCheckpointAt` is later than `lastRebuildOutcomeAt`, since only a forced rebuild writes one and a `FAILED` chip would otherwise stay critical for ever. **Round 3**: the truncation bounded length but not content — a `U+0000` or a split surrogate pair would be rejected at flush, losing the verdict *and* stranding `rebuild_requested` (the write is in a `finally`), so control characters are replaced and the cut steps off a high surrogate; the queue refusal is now **shutdown-aware** (`ApplicationShutdownSignal`, not the exception text) and keeps the flag when the pod is closing, closing **#204**; the value list in the migration comment, both `@Operation`s and the frontend schema doc named four of six outcomes; the scheduler's new catch does skip retention for a discarded site, which the guide had claimed it did not — stated and pinned by a `CheckpointSchedulerTest` case; and the UI mute is documented as one-way, since `lastCheckpointAt` moves only when a build advances the pointer.
- test-profile-scratch-directory: The `test` profile names both Parquet scratch directories, so no context taking the profile's defaults writes or deletes in the machine-wide temp directory (issue #187, the half #168 named and deliberately left open; the exception is #168's own per-class directories, named `dfm-it-scratch-*` so no sweeper prefix matches them). Undeclared, `delta.checkpoint.temp-dir` and `delta.batch-parquet.temp-dir` fall back to `${java.io.tmpdir}`, and `ParquetScratchOrphanSweeper`'s `@Scheduled` carries `initialDelayString = "0"` — so every cached Spring context swept the host's temp directory once at refresh (#167 slowed the cadence, not the refresh pass) and deleted any regular file named `checkpoint-*` or `batch-parquet-*` older than four hours, whoever wrote it; the suite was the perpetrator as well as #168's victim, and two worktrees running `./gradlew integrationTest` at once is the ordinary shape of `/github-issue-runner`. Option 1 of the ticket, not option 2: making the sweep inert under `test` leaves the suite writing production-shaped scratch into `/tmp` and removes the only place the scheduled sweeper runs against a real directory. Both keys now read `${dfm.test.parquet-scratch-root:build/test-scratch/parquet}/{checkpoint,batch-parquet}`, with the root supplied absolutely by `tasks.withType<Test>` (`layout.buildDirectory`) so it is per worktree and `clean` removes it, and the relative default keeping an IDE run inside the build tree; separate subdirectories per writer, the split #168 already makes for its own context. Two guards sharing one definition of "a directory this run owns" (`RunOwnedScratch`): `ParquetScratchTestProfileTest` on the fast gate (both keys declared, each resolved value inside the run's tree, the two directories distinct) and `ParquetScratchSweepIsolationIntegrationTest` on the wired context (the resolved directories are the run's own — the only guard that sees an OS environment override, since `DELTA_CHECKPOINT_TEMP_DIR` outranks every `application*.yml` — and an aged `checkpoint-*` in the configured directory is still deleted, so "fixed" cannot mean "switched off"). Both proven red by mutation. Review rejected two shapes: a probe planted in `java.io.tmpdir` (any other process sweeping that directory decides it, and it would fail accusing this suite of the defect it guards — the behaviour it checked is structural, since `sweep()` iterates exactly the directories the bean was constructed with) and defining the run's tree as an ancestor named `build` (an IntelliJ-built run compiles to `out/`, so the guard would go red on a build layout rather than on a regression). Test-only — no production code, REST, gRPC, DTO, migration, production configuration-key, metric, S3-key or frontend change; `k8s/` and the deployed `*_TEMP_DIR` keys untouched.
- prefix-walk-paged: The shared `ListObjectsV2` walk has a page-by-page form, and the orphan sweep uses it, so its heap is bounded by a page rather than by a site's history (issue #199, raised reviewing #198/#158). `S3PrefixLister.listAll` materialized a whole prefix before any caller could filter it, and `DeltaS3OrphanSweeper` then copied subsets of that into two more collections — one site's whole listing plus two derivations, on a scheduler thread, beside the checkpoint fold budget (#152/#178) and the Parquet scratch budget (#150), neither of which knows about it. The peak is one site's object count rather than the bucket's, which is why #158 shipped as it was; what makes it worth a ticket is that the sweep's **first deleting pass is by construction the largest listing this application ever takes** — its own premise is that superseded generations accumulated nightly for months with nothing reclaiming them. New `S3PrefixLister.forEachPage(client, bucket, prefix, Consumer<List<...>>)` returns `S3PrefixWalk(objectsRead, truncated)`; `listAll` is now that walk with a collecting consumer, so there is one implementation and the truncation contract of #122 is literally the same object in both. **The complete-listing callers keep their semantics unchanged**: the wipe compares every key against one instant and `requireCompleteKeys` (batch deletion, retention) needs the whole set or none, so both still call `listAll`. One behaviour the split *added*: the consumer runs **outside** the catch that classifies truncation, because this walk's consumer deletes objects and can therefore raise the very exception types the walk reads as "the listing stopped early" — a caller's failure reported as a short listing would be hidden behind a flag meaning the opposite. **What is bounded and what deliberately is not**: the listing is bounded by nothing, while the row set is bounded by what still exists, so the listing is consumed a page at a time and the row set stays **one read per site**, taken lazily on the first page that produces a candidate — no S3 call and no database call is added or removed, and this is a heap change and nothing else. The cost is stated rather than hidden: for a site whose prefix fits one page the ordering guard is unchanged, and beyond the first page it is weaker, with the **age window** carrying it; the checkpoint pointer read with those rows is older than the pages that follow, and an older pointer protects strictly more keys, so `couldStillBeAdopted` errs only towards keeping the object. A failed row read ends the **site**, every remaining page included, rather than the page that asked; the held-back and dry-run lines are accumulated and logged **once per site** with a ten-key sample, so an operator reads the same one line per prefix as before. `S3ChangelogSegmentStorage.walkPrefix` and `S3CheckpointStorage.walkPrefix` join their `listPrefix` twins — except on the segment side, where the materializing form had no caller left and is **removed** rather than kept as an invitation to restore the peak. **The delete is buffered rather than paged**, which review had to point out: a page and a `DeleteObjects` chunk are both 1000 keys, so deleting per page would have turned the sparse steady state into one round trip per page on a tick that walks every site prefix in the bucket — a site of two thousand pages holding four thousand thinly spread orphans would have taken up to two thousand round trips where the whole-listing version took four. Orphans are judged per page and queued, every full chunk goes out during the walk and the remainder in the `finally`, so the peak is under two chunks of keys and the bound this ticket is about is untouched. Pinned by tests on both sides: the walk hands pages over separately, keeps the pages already handed over on a mid-walk failure, and does **not** swallow a consumer's `S3Exception`; the sweep sends orphans thinly spread over two pages in **one** round trip, flushes a full chunk mid-walk, reads the row set once for three pages, and records "rows" *before* "walk-finished", which a materializing implementation cannot do. No REST, gRPC, proto, DTO, migration, configuration-key, metric-name, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("Objects no row references are reclaimed").
- s3-orphan-sweep: Objects under `delta/{siteId}/segments/` and `checkpoints/{siteId}/` that no row references are reclaimed, by one mechanism for both prefixes (issue #158, which folded **#160** — the same defect in the second prefix, and the hard part, proving an object is dead without a row to name it, is one design decision rather than two). Every object on these paths is written **before**, or independently of, the row that names it, and nothing reclaimed one that ended up with no row: both deleters collect keys *from* rows, the site history wipe walks these prefixes for the one site being wiped (#118/#122), `ChangelogRetentionService` prunes segments and never touches checkpoints, `ParquetScratchOrphanSweeper` (#127/#141) sweeps *local* scratch, and there is no bucket lifecycle rule for either. **The obvious fix is the wrong one and the ticket says why**: a compensating delete in the caller's `catch` cannot be safe, because an exception can surface *after* the transaction committed — an `afterCommit` synchronization or an `AFTER_COMMIT` listener throwing, and `BatchEventListener` and `BatchParquetFinalizationListener` both run there — so the delete would destroy a live, referenced object. Any compensation has to prove the transaction did **not** commit; a sweep proves the stronger thing directly, by asking the rows. `DeltaS3OrphanSweeper` does the same four things per site per prefix — list, keep the key shapes this application writes, drop everything younger than the age window, subtract the keys the rows still name — and the prefixes differ in one place only: which rows answer the last question. `changelog_segments.s3_key` for one; for the other the `checkpoints` keys **plus the frame at `site_sync_state.last_checkpoint_seq`**, the one live artifact no row stores, which is why `S3CheckpointStorage.frameKey` had to become public. **The site list comes from the bucket, not the database**, and that is not an optimization: `SiteService.deleteSite` hard-deletes the site row and touches neither prefix (its own Javadoc has asked for "periodic orphan detection" since 2025), so a deleted site's objects outlive every row that could enumerate them — the population with the most to reclaim. `S3PrefixLister` gains the delimiter twin of its existing walk (`listChildPrefixes`, `S3ChildPrefixListing`), truncating the same way. **Every guard fails towards keeping the object**, which is the half worth reviewing: an object is a candidate only when S3 reports it strictly older than `delta.s3-orphan.min-age-seconds` (**24 h**, and a missing `LastModified` counts as new), which is what protects a segment mid-commit and — much the longer window — a frame between `uploadFrame(N)` and the `recordCheckpoint(N)` that adopts it; only the three key shapes the writers produce are candidates, so an artifact kind added later accumulates as everything did before rather than being deleted by a sweeper that never heard of it; the rows are read **after** the listing, so a row committed in between still protects its object; a row set that could not be read skips the site outright rather than reading "no rows" as "no references"; and a truncated listing sweeps only what it read. Both directions are pinned by mutation — with the age filter removed four tests go red, with the frame protection removed one does — and by a LocalStack test for the three things a mock cannot prove (the delimiter listing really answers one prefix per site, the shapes match what the writers emit, the batched delete removes what it was handed). **On by default**, because an orphan is resolved by nothing else: `delta.s3-orphan.enabled` exists as the rollback, not as the safety. New keys `delta.s3-orphan.{enabled,min-age-seconds, sweep-ms,initial-delay-ms}` (24 h cadence, first pass 10 min after start — nothing here is crash recovery, unlike the queue-drain sweeps). New meters `delta.s3-orphan.reclaimed` and `delta.s3-orphan.delete-failed`, tagged `prefix=segments|checkpoints`, every series registered at zero; read them asymmetrically — under `segments` a steady rate means ingestion commits are failing after their upload, under `checkpoints` it is the ordinary superseded generation of every advancing build, so a **zero** rate there is the surprising reading. The tick joins the #146 inventory as `Cost.LONG` (it walks every site prefix in the bucket), which moves the connection-pool floor to `5 long ticks + 2 request reserve = 7 <= 10` — and the borrowed count is now an over-estimate by **two**, since neither the checkpoint build nor this sweep holds a connection across S3 (#164's rule: each repository call is its own short transaction). It is safe beside the other ticks for the reason every deleter there is: it only ever deletes objects older than a day that no row names, and everything a live build, commit or neighbouring tick is working on is younger by orders of magnitude. **The one number an operator must not get wrong** is the age window: below the longest possible checkpoint build a live frame can be deleted, and such a site reads as `history_gone` and gives its checkpoint rows up after `delta.checkpoint.max-materialize-attempts` nights (#149) — raising it costs only storage. No REST, gRPC, proto, DTO, migration, existing configuration-key, existing metric-name, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("Objects no row references are reclaimed", Metrics). **Two review findings changed the design rather than the prose.** The first: nothing establishes that the bucket belongs to *this* database, and this is the first deleter that reads "no rows for this site" as "dead" — two deployments sharing a bucket keep separate databases and therefore separate site ids, so each would have deleted the other's changelog and checkpoint seed ten minutes after startup. A site's own `sites` row is the ownership proof and is exact, so a prefix whose site this database has never heard of is left alone and logged unless `delta.s3-orphan.reclaim-unknown-sites` (default **false**) declares the bucket exclusive — which keeps the two populations this ticket was opened for (a failed commit's segment, every advancing build's superseded generation) reclaimed by default, since both belong to sites that still exist, and puts only the hard-deleted-site case behind the acknowledgement. The second: `delta.s3-orphan.delete-failed` counted the SDK's error *entries*, and `deleteObjects` records one per failed 1000-key chunk, so a bucket-wide denial — the case the meter exists for — would have read as a trickle; it counts `candidates - deleted`, which is truthful in both branches and makes the two counters sum to the candidate set. Three smaller ones: the age-window validation now runs only when the sweep is enabled (a rollback that crash-loops the pod on the value it is rolling back is not one), the integration test purges both prefixes before and after (checkpoint keys carry a sequence, not a run identity, so an earlier class's `_frame/seq=2/` would have made its precondition false-green — #168's lesson), and `delta.s3-orphan.reclaimed` says out loud that it is per replica. **Two things were deliberately not changed.** The sweep is *not* serialized across replicas: both obvious locks (`pg_advisory_xact_lock`, a session-level lock) would hold a connection for the whole walk, the exact hold #164 removed from the queue workers, while deletes are idempotent — an overlap costs a duplicate listing and a duplicate count, nothing else. And a detached `s3_key_parquet` is now **destructive with a one-day fuse**: the last good object of a table retired by #149 used to sit unreachable in the bucket and is now reclaimed. That is the intended reading of "no row ⇒ dead" — nothing ever re-attaches an old key, a repair writes a new object — and it is stated in the guide rather than special-cased, because no rule could tell that object from a superseded one. **Review round 2 changed the shipped defaults and closed one race.** The sweep now **reports instead of deleting** on a fresh deployment — `delta.s3-orphan.dry-run` ships **true**, logging one INFO per prefix with a count and a sample of keys — because the set it would take on a deployment running for months cannot be inspected after the fact and includes the last good `snapshot.parquet` of every table whose key `abandonStaleSnapshot` has ever detached, which an operator can still re-attach by hand today; the deployment that ships this happens before anyone reads a guide, so the acknowledgement had to be the default rather than the documentation. The race: a **checkpoint key is `seq`-addressed and therefore rewritable**, unlike a segment key with its freshly minted id — a build uploads at a sequence above the pointer and adopts it a moment later, so a frame that was weeks old and unreferenced at listing time could become the live seed before the delete landed, and the guard table's claim that every guard fails towards keeping the object was not true for that one. Anything at or above `last_checkpoint_seq` is now left alone; a stranded frame waits until the pointer passes it, which a live site does nightly, and a site with no sync-state row (the hard-deleted case) has no pointer and cannot be built either, so nothing there needs protecting. Three smaller ones: the delete is chunked in this class as well as inside `deleteObjects`, because that method catches `S3Exception` but not `SdkClientException`, so a network failure part-way through would have reported already-deleted objects as left behind; the ownership read joined the same catch as the row read, so a pool blip on one site no longer ends the pass; and the test profile pins `enabled: false` structurally instead of relying on a suite shorter than the 10-minute initial delay (#167's rule about incidental safety). The ownership claim was also corrected: the `sites` row proves **site-id knowledge, not bucket exclusivity** — a database restored from another environment's dump shares the ids — so that precondition is stated as one an operator checks by hand. **Round 3** found that the seq guard round 2 added had a hole of its own and closed three robustness gaps. The hole: `last_checkpoint_seq` is **zero** for a site that has never completed a build and for every site after a wipe or a re-baseline, so `seq >= pointer` made the whole `checkpoints/{siteId}/` prefix immune — a site wiped at five million would never have been swept, since its restarted counters take months or for ever to climb back, which is precisely the population the wipe's own truncated prefix walk (#122/#123) leaves behind. Zero is now read as "no checkpoint", the same test `CheckpointService` itself applies before seeding from a frame. Three more: an unparseable `seq` (the shape filter bounds the digits by nothing, so a key above `Long.MAX_VALUE` reaches the parse) now keeps its object, as its own comment already promised instead of throwing; `sweepSite` is wrapped per site, so anything escaping a path the inner catches do not cover costs one site rather than the rest of the pass **and** the second prefix; and the WARN says "see the failure logged above" instead of printing an empty error list on the throw path. Plus a third meter, **`delta.s3-orphan.candidates`** — counted before the dry-run branch, because with dry-run shipping true `reclaimed` stays flat at zero for ever and an alert written on it would page on a deployment that simply has not been switched to deleting yet; once the flag is off, `candidates - reclaimed - delete-failed` is zero by construction. One finding was **deliberately deferred with a ticket**: `S3PrefixLister` materializes a whole prefix, and this sweep's first deleting pass is by construction the largest listing this application ever takes — bounded by one site's history rather than the bucket's, a few megabytes for a site with fifty tables and two years of builds, and the same listing a wipe already takes, so it ships as is and the page-by-page walk is **#199**. **Round 4** was mostly about a contradiction this ticket introduced elsewhere: `spring.task.scheduling.pool.size` is derived as "the long ticks plus one for the burst of short ticks on the same second", and adding a fifth `Cost.LONG` tick spent that margin without the derivation beside the key being updated — the prose still said four of fifteen while the connection-floor paragraph in the same file already said five. **The pool moves 6 → 7**, which is what the comment's own "adding a scheduled task that blocks means revisiting this" prescribes; it stays below `spring.datasource.hikari.maximum-pool-size` (10), and the connection floor is unchanged at `5 long ticks + 2 request reserve = 7` because that term counts long *ticks*, not scheduler threads. `BackgroundConnectionDemandTest` caught it (its audited total moves 34 → 35), which is the guard doing exactly what #161 built it for. Three smaller ones: `listSites()` was the last S3 call outside a catch, so a failure the lister does not convert into a truncated result would have cost the *other* prefix as well; an unknown site now has its candidates **counted before** it is held back, since otherwise the population `reclaim-unknown-sites` governs is invisible until the flag asserting its precondition is already set — a dry run that cannot size the thing it exists to size; and both the guide and the meter's Javadoc now say that `delta.s3-orphan.candidates` is a **census, not an arrival rate** while the sweep is not deleting, because nothing removes the backlog between passes and a rate alert would read a static backlog as that many new orphans a day.
- delta-sql-inactive-branch-test: The delta-SQL queue's inactive-activation branch has a test (issue #175, the gap #159 named and left open). Since 026 `BitBiPlugin.execute` does nothing on `BATCH_COMPLETED` but wake the sweep worker, so the decision that an account without an **active** bit-bi activation gets no SQL lives in `DeltaSqlQueueService.processNextPending()` — and nothing reached it: `BitBiDeltaSqlIntegrationTest` only ever drained with an active activation, and `SqlGenerationIntegrationTest`'s dispatcher test can only reach `PluginEventDispatcher`'s early return. Two methods, one per **way into** the branch — a deactivated activation (the `isActive` filter) and no activation row at all (the empty `Optional`) — share one helper asserting all three observables of a segment the method seeded: no `plugin_sql_generations` row for that batch, `plugin_sql_at` **set**, and `sql.generation.delta.segments.skipped.inactive` incremented (read as a delta around the drain, since the registry belongs to the shared Spring context). The mark is the property the ticket is about — the branch is not a plain `return` precisely so those segments do not accumulate — and the counter is what says *skipped* rather than lost. #159's discipline is kept: scoped to the batches the method seeded, waited for rather than sampled. The counter is the assertion that needed care (two review rounds): the registry is **this** context's while the row is claimable by any of them, so the queue is emptied first and the claim loop deliberately does **not** require this thread to win — a worker of this same context moves this same registry, and demanding the local call win the race was itself a flake; inferring "my call marked it" from *pending before, processed after* was strictly weaker and silently skipped the assertion when it could not attribute. `drainQueue()` is now **bounded by a deadline**: a claimed-but-unmarked segment is handed straight back by `findNextPendingPluginSql`, so that failure mode used to hang the suite instead of failing it — a wall clock rather than an iteration count, because the queue is global (no site predicate, and `test-data.sql` clears only the `%.example.com` sites) and a count would call another class's healthy backlog a stuck row. The tests were proven red **by mutation**, since the branch already exists: dropping `.filter(AccountPlugin::isActive)` fails the deactivated case, returning early instead of marking fails both, dropping the counter fails both. Metric name unchanged (published contract). Test-only — no production code, REST, gRPC, DTO, migration, configuration-key, metric-name, S3-key or frontend change.
- scratch-directory-budget: One key bounds the whole file-backed Parquet scratch **directory**, where every guard before it bounded a single file (issue #150, split out of #138 and named as out of scope by #131 before that). `delta.checkpoint.max-temp-bytes` bounds one table snapshot, `delta.checkpoint.max-frame-temp-bytes` one reload frame, `delta.batch-parquet.max-temp-bytes` one completed-batch artifact — and the thing that evicts the pod is the directory they share, whose file **count** no per-file key can bound: a completed-batch build opens one scratch file per claimed table (#038), so a ten-table batch puts ten files on the 6Gi volume however low that ceiling is set. #138's deployed inequality (`2 x max(table, frame) + max-concurrent x batch <= sizeLimit - 1Gi`) was therefore a **floor on the guarantee, not the budget**, and it said so. New `delta.parquet.max-scratch-bytes` (`DELTA_PARQUET_MAX_SCRATCH_BYTES`, **0 = unbounded**, the shipped default, so an upgrade changes nothing) is held by `ParquetScratchBudget` and taken as a `ScratchLease` beside each scratch file, released when the file is deleted — after the delete, not after the upload, since the bytes are on the volume until the file is gone. **Charged as bytes are written, not reserved at the ceiling**: the ticket offered both, and the pessimistic form cannot work here, because the deployed ceilings are 1 GiB against artifacts in the low hundreds of MiB, so a three-table batch would reserve 3 GiB it never uses and be refused for ever on a 5 GiB budget. The two counting streams that already enforce the per-file ceilings (`CappedOutputStream`, `FileOutputFile`) do the charging, so a writer is stopped mid-file by either bound in the same place and by the same mechanism. **The cost of a shared running total is stated rather than hidden**, because it is exactly what #178 rejected for the heap twin of this budget: a total cannot choose *which* writer to refuse — the byte that crosses it belongs to whoever happens to be writing one — so two large writers can each take half and both be stopped where either alone would have fitted. #178 could answer that with exclusion (a fair `Semaphore(1)`, one fold at a time) because one fold at a time is a real mode of operation; disk cannot, because a batch build genuinely needs one open file per claimed table and serializing them means replaying the segments once per table — the multiplier #038 removed. What **does** carry over from #178 unchanged is the rule about reporting: transient contention never becomes a tag value on a meter contracted to mean permanent. So `ScratchBudgetExceededException` is its own type (not a subclass of `ArtifactSizeLimitExceededException`, whose catches mean "this artifact is deterministically too big"), and a completed-batch artifact takes the ordinary backoff instead of the first-attempt `ABANDONED` its own ceiling earns it (which falls out of `DeltaParquetWriter.failure()` classifying only `ArtifactSizeLimitExceededException` as permanent), while on the **checkpoint** side — frame *or* table snapshot — the build ends, off `delta.checkpoint.builds.aborted` and off `delta.checkpoint.tables.unmaterialized` alike. **Two review rounds went into that last sentence and both corrections matter.** The first draft skipped the table and fell through to `abandonStaleSnapshot`, which on an advancing seq detaches `s3_key_parquet` — a healthy last-good snapshot 404ing for Bit BI, Parquet Export and the Delta Sync download, plus a spent `materialize_attempts` against `delta.checkpoint.tables.given-up`, for a neighbouring batch worker's disk use. Round 1 replaced that with leaving the row untouched; **round 2 showed that was worse**, and the case is worth remembering: the pointer still advanced, so the table's row stayed at the old seq with *nothing* marking it as owing a rewrite — the nightly rematerialize keys on a **null** `s3_key_parquet` — and a site that then went quiet served a snapshot silently missing every change in between, indefinitely, with retention having already pruned the segments below the new pointer. Sharper still on a site's **first** build, where `findOrCreate`'s row is never saved either: a refusal across every table left `checkpoints` empty with the pointer advanced, and `CheckpointFileQueryService` reads "no checkpoint rows" as "not a Delta site yet" and would have handed a Bit BI client the historical uploaded CSVs as its current baseline. Ending the build has none of that, and it is not a new policy but the one **#112 already wrote down** for an unusable scratch directory, in the same words: a systemic scratch failure must not be counted as per-table skips, because "skipping would detach every last-good snapshot while the pointer advanced". So `delta.checkpoint.tables.unmaterialized` gains **no new tag value** after all, and `delta.parquet.scratch.refused{writer=...}` is the whole of the reporting. The classification walks the **cause chain** (as `DeltaParquetWriter.failure()` already does for the per-file exception), because nothing wraps it today but a future wrap would fall through to `parquet_failed` and do the detach this decision exists to avoid. Two more corrections from round 1: the refusal message printed the **whole** budget where it said "left to it" — with 4.9 GiB held by neighbours a writer refused for 1 MiB read like the "artifact too big" verdict this type exists to distinguish itself from, and `DeltaParquetWriter.failure()` copies that text verbatim into `batch_parquet_artifacts.last_error` where it is the operator's primary diagnostic — so it now names the bytes actually free; and the refusal is counted **once per lease** rather than once per refused write, because `FileOutputFile` does not latch the way `CappedOutputStream` does (Parquet unwinds a write failure through a `close()` that still emits its footer), which would otherwise have reported two or more refusals per refused artifact and a different number for the frame. Two meters, both registered in the budget over the injected `MeterRegistry` (the `CheckpointGivenUpMetrics`/`S3CheckpointStorage` shape, avoiding a cycle with `DeltaMetrics`, which documents them without owning them): **`delta.parquet.scratch.refused`** `{writer=checkpoint_frame|checkpoint_table|batch_artifact}`, every value registered at zero so an alert predates the first refusal, and **`delta.parquet.scratch.bytes`**, a gauge of live reserved bytes that follows the writers **even when no budget is configured** — unbounded is the default, so `max_over_time` of that series against the volume is the only way to size the key before turning it on. Reservation is **chunked** at 1 MiB so a per-byte gzip write is not a per-byte atomic operation; the over-reservation that costs is at most one chunk per live writer, and it errs towards refusing early. Deployed value in `k8s/base/configmap.yaml` beside the `*_TEMP_DIR` keys, for #138's reason (the process cannot see how large the directory it was handed is): **5 GiB**, the 6Gi `parquet-scratch` `sizeLimit` less the gigabyte kept free for restart residue — which no lease covers, since the process that held them is gone — and for kubelet acting on usage *exceeding* the limit. Per JVM, so it is a true bound only where `delta.parquet.scratch-private-to-pod` (#141) holds, which the deployed `emptyDir` does. `ParquetScratchCeilingBudgetTest` drops the multiplier and asserts the subtraction, keeps the frame-wider-than-snapshot invariant and the manifest-drift guards, and adds one: every per-file ceiling must sit **at or under** the directory budget, since a ceiling above it can never be reached and would be dead configuration that reads as live. The per-file ceilings and `delta.batch-parquet.max-concurrent` are otherwise **unchanged** — they keep their per-artifact job, and the `2 x` #178 left conservative simply disappears rather than being retuned. **One asymmetry is documented rather than fixed** and was filed from the same review as **#193**: since #153 the frame is written first and is the largest file a build produces, and `CheckpointScheduler` walks sites serially, so a directory held full for the length of the 02:00 sweep aborts *every* site's build at its first write and freezes retention fleet-wide for that night — where the batch side degrades one artifact at a time. Nothing is lost (the next night repeats the fold) and the pre-#150 behaviour was a kubelet eviction of the pod, which is worse, but the right split of the pool needs a number nobody has yet, which is what `delta.parquet.scratch.bytes` is now there to supply. Round 3 added three more, all small and all about the contract rather than the arithmetic: a closed `ScratchLease` now ignores a later charge (through a closed lease `granted` is zero again, so the whole file's bytes would be taken from the directory with nobody left to release them — a permanent shrink for the life of the pod, and the exact shape a future ordering slip would take); the "409, not 404" claim for a refused batch artifact is qualified in both guides, since the type distinction buys back the **first attempt, not the cap** — a directory full across the whole backoff window still exhausts `max-attempts` and ends `ABANDONED`; and the leases are released even when the scratch file could not be deleted, which is now stated with its reasoning rather than left contradicting the comment above it (holding one would shrink the directory permanently and end every later build, while an undeleted file is the same ownerless residue the reserved gigabyte and `ParquetScratchOrphanSweeper` already cover). No REST, gRPC, proto, DTO, migration, existing configuration-key, existing metric-name, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("Sizing note", Metrics), `docs/cr-unified-batch-parquet.md`.
- rollback-audit-guard: `Should not audit a regeneration that rolled back` guards its invariant at the listener that owns it, instead of through a path that stopped working (issue #172). **Neither of the ticket's two candidate causes was right, and the evidence was in the failure line all along**: both recorded reds — PR #166 sha `41a15110` and PR #180 sha `6f076501` — are `AssertionError at PluginHistoryIntegrationTest.java:127`, the fixture's `orElseThrow(... "fixture did not produce a generation")`, not the audit assertion twenty lines below it. That is #174: `plugin.sql-generation.heap-threshold-percent: 100` did not disable the memory-pressure abort, `generateSqlForBatch` returned `Optional.empty()` whenever the single `./gradlew test` JVM went above 99% of `max`, and the test could not build its fixture; fixed in `4fe3150d`. The audit assertion had never once been the thing that failed — and by then it could no longer fail at all: #164 gave `SqlGenerationService.regenerateForBatch` a `refuseIfTransactionActive()` guard and left `PluginHistoryService.regenerateSql` `@Transactional` around it, so the call throws before regenerating anything, and `assertThatThrownBy(...).isInstanceOf(IllegalStateException.class)` accepted that refusal as the test's own sentinel failure. Zero rows meant "nothing ran". Proven by adding `.hasMessage("caller fails after regenerating")`, red on `develop` against the #164 refusal text — and the same hole is a **live 409 on both Regenerate SQL endpoints and the My Plugins button behind them**, filed as **#190** rather than fixed here, because moving the regeneration out of the caller's transaction is a behaviour decision with its own consequence for the audit (published with no transaction active, `fallbackExecution = true` writes it immediately, so no rollback can take it back — already true for `SQL_GENERATION_COMPLETED` since #164). So the vehicle is retired rather than repaired: the entry is published through `PluginAuditService.logSqlRegenerationCompleted`, the production writer of that action type, into a `TransactionTemplate` that then throws. The account is the method's own `UUID`, so the count names what this method produced instead of every row the shared `TEST_ACCOUNT_ID` has (the ticket's isolation hypothesis, closed by construction, and with it the DELETE-then-count window); no batch, CSV, S3 or `SqlGenerationService` is built, so the one thing that actually went red is gone rather than made less likely; and a **committing** publication is asserted right after the rolled-back one, because "zero rows" is exactly the assertion that cannot tell a working guard from a write that is broken, dropped or never wired. Power checked the way #171 checked its own — `AFTER_COMMIT` mutated to `AFTER_COMPLETION` turns it red — and review made that one-off a standing guard: every test in `PluginAuditEventListenerTest` invokes a listener method **directly**, so the annotations deciding whether Spring calls it at all were pinned by nothing; two reflective assertions in the `BatchEventListenerPhaseTest` shape now hold `phase` *and* `fallbackExecution` on both methods. One hazard is deliberately **not** guarded here and is recorded on #190 instead: `regenerateSql` writes after the generation returns (`markAsSuperseded` + save), so once #190 moves the generation out of the caller's transaction, a failure in those two lines rolls the supersede back while the entry stands — this invariant reached by a route that does not exist yet. The sibling `shouldAuditRolledBackHistoryClear` (whose `clearHistory` vehicle still works) keeps its fixture, which it needs, but gains the message assertion whose absence caused all of this. Test-only — no production code, REST, gRPC, DTO, migration, configuration-key, metric, S3-key or frontend change.
- drop-comparison-executor: `AsyncConfiguration#comparisonExecutor` is gone — core 2 / max 5 / queue 10, `initialize()` called, and no `@Async("comparisonExecutor")`, no `@Qualifier`, no injection anywhere in `src/main` or `src/test` (issue #165, found by #161's audit). The ticket's fork — delete, or add the caller if an async comparison path was intended and lost — is settled by the history: the pool and the method it names in its own Javadoc (`ComparisonService.createComparisonAsync`) arrived together in `570a0ec9`, and `fd29ff4d` deleted the method as "unused `@Async` infrastructure … synchronous processing is used for MVP", both on the `009-markdown-user-story` branch — so it was orphaned **before** feature 009 merged and never had a caller on `develop`. Its cost was misdirection in the one place that is expensive: #161 had to enumerate every background pool that can take a connection, and recorded it as `Hold.NONE` pointing here rather than discounting it. The derivation does not move (`Hold.NONE` never entered a sum): `AUDITED_BACKGROUND_THREADS` stays **34**, the floor stays `4 + 2 = 6 <= 10`, the guide's pool list never named it. **Operator-visible**: Boot binds every `ThreadPoolTaskExecutor`, so `/actuator/prometheus` **loses** the `executor_*{name="comparisonExecutor"}` family — always an idle pool, but a panel naming it goes empty rather than to zero (the #146/#171 precedent for calling a changed `executor_*` series out). `@EnableAsync` stays on the class, and review corrected the reason: `PluginAsyncConfiguration` carries it too, every `@Async` site is an `@Async("pluginExecutor")` method in the plugin package, and the annotation is idempotent — so this one is **redundant** rather than load-bearing, kept as the application-wide declaration instead of leaving async proxying to depend on a plugin-package configuration. The class Javadoc, which described only the deleted pool down to a usage example of the vanished method, is rewritten around that and around `deltaRebuildExecutor` (reached by `@Qualifier` + direct submit, not `@Async`). Test-first was the inventory itself — removing the entry from `BackgroundConnectionDemandTest` with the bean still present failed `shouldFindExactlyTheAuditedExecutorBeans` and `shouldFindExactlyTheAuditedPoolConstructions` (`AsyncConfiguration.java` 2 → 1), so no new test. What that guard is worth on a re-declaration is narrower than it looks, and review made both the comment and this entry say so: the scan fails on *any* new `@Bean` returning an `Executor` and is satisfied once someone classifies it, `Hold.NONE` included — exactly what carried this bean through the whole of #161. It forces the judgement; noticing that nothing can reach the pool stays a reviewer's job. `specs/009-markdown-user-story/` is deliberately untouched: it records what that feature planned, and its own PR-review commit already contradicted it. No REST, gRPC, proto, DTO, migration, configuration-key, metric-**name**, S3-key or frontend change.
- checkpoint-scratch-test-isolation: `CheckpointParquetIntegrationTest` writes and lists its checkpoint scratch in a directory of its own instead of the machine-wide `java.io.tmpdir` (issue #168). The test profile declares neither `delta.checkpoint.temp-dir` nor `delta.batch-parquet.temp-dir`, so both fell back to the host's temp directory and the leak assertion was a **difference** between two listings of it. The direction of the failure is the interesting part: the class never left a file, it *lost* a pre-existing one — `scratchBefore` held a `checkpoint-*` file the second listing no longer had, because another JVM's `ParquetScratchOrphanSweeper` deleted it by age (#127/#141). Two worktrees running `./gradlew integrationTest` at once (`/github-issue-runner`) produce that routinely, which is how it was seen while working #149; possible from the day the assertion was written, and invisible on a rerun. `@DynamicPropertySource` now points both keys at directories this class creates, so the listing is **exact** rather than differential — no `checkpoint-<site>` prefix filter, the directory must simply be empty, which also catches a future writer that picks another name. `@DynamicPropertySource` rather than `@TestPropertySource` because a literal path is the same string in every worktree; only `Files.createTempDirectory` is unique per JVM. It costs one more cached Spring context (the customizer is part of the cache key), the price the three classes already carrying `@TestPropertySource` pay. The checkpoint and batch-parquet directories are **separate**, so a completed-batch queue drain in this context cannot put a file in the directory the checkpoint assertion requires empty — and overriding the batch key at all is what keeps this context's sweeper off the host's `/tmp`. Audit of the ticket's second checkbox: every other scratch-directory listing (`CheckpointServiceTest`, `BatchParquetFinalizationServiceTest`, `ParquetScratchOrphanSweeperTest`) already lists a JUnit `@TempDir`. Deliberately not fixed here: every *other* integration context still sweeps `java.io.tmpdir` and deletes host files named `checkpoint-*` / `batch-parquet-*` older than four hours — the suite is perpetrator as well as victim — a whole-profile decision filed as **#187**. Test-only — no production code, REST, gRPC, DTO, migration, configuration-key, metric, S3-key or frontend change.
- audit-listener-own-lane: The deferred plugin audit write can no longer be handed back to the thread that published it (issue #171, the last of the two exceptions #161 documented rather than asserted away). `PluginAuditEventListener.onAuditEntryReady` carried `@Async("pluginExecutor")` + `@Transactional(REQUIRES_NEW)` + `@TransactionalEventListener(AFTER_COMMIT)`; with that pool full (10 threads, 50 queue slots) `CallerRunsPolicy` ran the listener **inline on the publishing thread**, which is inside the commit synchronization with its own `ConnectionHolder` still bound (Spring releases it in `afterCompletion`, not `afterCommit`), so the write asked for a **second connection while holding one** — and an exception from an `afterCommit` callback propagates to the caller of `commit()`, so a 30 s `connection-timeout` surfaced as a failure of an operation that had already committed. **The ticket's second candidate — drop `REQUIRES_NEW` — is wrong**: on the inline path `REQUIRED` joins the publisher's already-committed transaction (`ConnectionHolder.transactionActive` is cleared in `doCleanupAfterCompletion`, after the trigger) and the row is silently lost. The fix is a lane of its own **plus** a guard: new `pluginAuditExecutor` (2 threads, queue 500, default `AbortPolicy`, and a shutdown that **discards the queue** — `shutdownNow`, 5 s for the two in-flight writes, daemon threads — because waiting keeps executing the whole queue while `awaitTerminationSeconds` only bounds how long the container blocks, and non-daemon threads would then hold the JVM open past `terminationGracePeriodSeconds: 30`) carries both listener methods, while `pluginExecutor` keeps `CallerRunsPolicy` for plugin dispatch and the immediate `PluginAuditService` methods, which are plain `REQUIRED` and do not have this shape. **The hand-off is an explicit `execute`, not `@Async`** (the correction review forced): a rejection handler receives the proxy's opaque `FutureTask` and could only print pool statistics, so submitting by hand puts the `RejectedExecutionException` where the entry still is and the ERROR line names plugin, account and action — and the abort is safe because the listener catches it instead of letting it reach the publisher. `persist` also refuses outright when `TransactionSynchronizationManager.isActualTransactionActive()`, so the invariant is a property of the write rather than of the executor in front of it. That check needed the transaction off the listener — a package-private `PluginAuditEntryWriter` bean owns the `REQUIRES_NEW` (a `@Transactional` method invoked on `this` is not proxied, the #147 shape). Proven by an integration test that fills the executor **until it actually refuses**, publishes inside a real transaction and asserts the row is absent the instant the publishing thread returns; verified red against an inline executor with the guard removed. It extends `BaseIntegrationTest` so it joins the shared context rather than caching one more (#167's residual drain). `BackgroundConnectionDemandTest` drops the exception from its documentation, adds the bean at `Hold.SHORT` and moves the audited total **32 → 34**; the floor is unchanged at `4 long ticks + 2 request reserve = 6 <= 10`. Round 2 also made the rejection ERROR quote the refusal's own message (`TaskRejectedException` also means "shutting down", and a routine rollout must not read as a database problem) and recorded a free gain: the catch now sits **outside** the `REQUIRES_NEW` boundary, so a failed `save` no longer throws `UnexpectedRollbackException` out of the listener. The trade: under saturation, and now also when the pod stops, the entry is lost rather than written at the publisher's expense. No REST, gRPC, proto, DTO, migration, configuration-key, metric-**name**, S3-key or frontend change; `/actuator/prometheus` gains an `executor_*{name="pluginAuditExecutor"}` family, since Boot binds every `ThreadPoolTaskExecutor`. See `docs/delta-client-v2-guide.md` ("The deferred plugin audit write has a lane of its own").
- shared-fold-heap-budget: The checkpoint fold's heap ceiling is a reservation for the **process**, not a fresh allowance every build gets a copy of (issue #178, raised reviewing #177). `delta.checkpoint.max-fold-bytes` (#152) is enforced by one `BudgetedFold` per build, and one JVM holds two: `CheckpointScheduler`'s `ReentrantLock` serializes the cron thread alone, while `DeltaCheckpointRebuildService` runs `rebuildFromFrame` on the separate single-thread `deltaRebuildExecutor` (and `resumePendingRebuilds()` fires one at startup). Two folds at 45% of the budget each crossed nothing, were refused nothing, left `delta.checkpoint.builds.aborted` at zero — and `OOMKilled` the pod with in-flight ingest, the exact failure #152 exists to replace. **Exclusion rather than a shared running total**, the ticket's second option instead of its `AtomicLong` sketch: when the sum crosses, the record that crosses it belongs to whichever build happens to be applying one, so the nightly build of a small site could be refused because an operator clicked "rebuild" on a large one — a regression against the path #152 protected — and that refusal would have to be reported somewhere, which for a condition clearing the moment the neighbour finishes cannot be `builds.aborted` without breaking that meter's "never repairs itself" contract (#153). New `CheckpointFoldBudget` (a **fair** `Semaphore(1)`) lets one build fold at a time, which is what makes the existing number a bound on the process at all; a collision's victim is deterministically the build that arrived second, and its outcome is a **deferral**. The reservation covers the **whole build**, not the fold loop — the folded state is what `writeSnapshots` iterates, so the heap is held until the last table is uploaded. A build that cannot have it within new `delta.checkpoint.fold-wait-seconds` (`DELTA_CHECKPOINT_FOLD_WAIT_SECONDS`, default **600**; 0 = do not wait) throws `CheckpointFoldBudget.BuildDeferredException` — thrown rather than returned as an empty fold for the #157/#162 reason, since `DeltaCheckpointRebuildService` cannot tell an empty fold from a finished build — and is counted on new **`delta.checkpoint.builds.deferred`** (untagged, registered at zero). `CheckpointScheduler` logs it, skips retention for that site (the pointer did not move) and carries on; the forced rebuild **releases** `rebuild_requested` and says to ask again, settled like the #157 read denial and not like the #162 shutdown, because nothing re-drives a held flag here. Three rounds of review corrected the wait, and round 3 added: only a **spent** wait is counted on `builds.deferred` and logged at WARN (`waitWasSpent()`) — the sweep's non-blocking probes after the first deferral would otherwise add ~400 increments per collision, for which the meter's own prescribed remedy is wrong; the "stop waiting" latch is dropped whenever a site *took* the budget, success or failure (a read denial fires for every site of a tick and used to leave the rest of the pass probing); the permit is acquired inside the `try` whose `finally` releases it, since a throwing meter would otherwise leak the process's only permit for the life of the pod; and the residual is stated rather than implied — the per-pass rule bounds the tick's **duration, not the collision's reach**, so a holder outlasting both waits costs the night, which is the deliberate trade against a stuck build parking a scheduler thread and the build lock for `N x` the wait. The corrections: it is paid **once per pass, not once per site** (`buildCheckpoint(siteId, mayWait)`), since a holder that never finished would otherwise turn a 200-site tick into `200 x` the wait and freeze retention for every site rather than the contended one — and, because latching that for the whole tick would hand one long rebuild the entire night, deferred sites are retried in **one** further pass at the end (at most two waits per tick); the budget is taken **before** the sync state, segment list and frame presence are read, since a rebuild parked behind the sweep otherwise folded a segment list that retention had already deleted behind the advanced pointer; a wait **cut short** by the shutdown is kept off `builds.deferred` (`endedEarly()`), because a rollout must not move an alerting series; the wait is clamped at a day, since saturating seconds→millis had moved the overflow into the nanosecond deadline where a very large key collapsed it to one 500 ms slice; and it is **shutdown-aware** (sliced `tryAcquire` re-reading `ApplicationShutdownSignal`), because `deltaRebuildExecutor` has `waitForTasksToCompleteOnShutdown(true)` and non-daemon threads, so an unaware wait would hold context close for the whole `awaitTerminationSeconds` — and a shutdown-caused deferral keeps the rebuild flag (#162) instead of releasing it, while `CheckpointService` re-checks the signal right after acquiring so an inherited budget does not fold a site during the grace period; and the wait got a meter, **`delta.checkpoint.fold.wait`**, because the budget is taken *outside* `phase=total` so neither a deferred build **nor a build that waited nine minutes and then ran** shows on `delta.checkpoint.duration`, and `builds.deferred` misses the second one too. One consequence stated rather than hidden: an **idle visit takes the budget too**, for the length of the one query answering "nothing to rematerialize", and can in principle be deferred — the alternative was moving that probe outside `phase=total`, which #149 deliberately put inside it. Per JVM deliberately — heap is per pod. **The `2 x` in the disk formula is now conservative** rather than tight, since two checkpoint builds can no longer overlap, but is deliberately left where it is: the deployed ceilings and the directory-wide reservation are **#150**, for which this exclusion is a candidate shape. No REST, gRPC, proto, DTO, migration, S3-key, existing configuration-key or frontend change. See `docs/delta-client-v2-guide.md` ("The first bound is heap", Metrics).
- heap-threshold-disable: `plugin.sql-generation.heap-threshold-percent: 100` disables the memory-pressure abort, which is what it was always taken to mean and never did (issue #174). `SqlGenerationService.isMemoryPressureHigh()` compared `>=` against a reading `getHeapUsagePercent()` **ceiling**-rounds, so any usage strictly above 99% reported 100 and tripped a threshold of 100 — `generateSqlContent` returned null, `generateSqlForBatch` an `Optional.empty()` that reads as "no changes detected", and nothing retried. **Three** places set 100 with a comment saying they were switching the check off: `application-test.yml` (so **every** Spring integration test that generates SQL carried the latent abort, surfacing as a `SqlGenerationServiceTest` assertion or an `awaitGenerationFor` timeout in whichever class ran when the single `./gradlew test` JVM's heap got close enough to `max`), `SqlGenerationServiceTest`, and `SqlGenerationConcurrencyTest` — the third named by review, and the one that matters most as evidence, since it is a class already tracked as intermittently red on a clean tree. The comparison is now **strict**, the ticket's first option and the only one of its three that fixes both halves: the reading is clamped at 100, so 100 is a true off switch, **and** for an integer threshold `T` the identity `ceil(x) > T ⟺ x > T` removes the rounding artifact the third option targeted — the predicate is exactly "usage strictly above `T`%", where before it fired from `T-1` upwards. A documented sentinel (option 2) was rejected as the only one leaving the arithmetic wrong at the shipped default of 80. Production at 80 shifts by up to one percentage point toward aborting **less**, and the threshold now means what `application.yml` says beside it. The clamp is the load-bearing half of "100 disables it": without it the guarantee would rest on the collector never reporting `used > max`, and a reading of 101 would abort while startup had just logged the check as disabled — so `heapUsagePercent(used, max)` is a pure function tested directly and `getHeapUsagePercent()` only reads the `MemoryMXBean` into it. `init()` also logs the value and whether it disables the check, because the abort's only other signal is `sql.generation.aborted.memory_pressure` (name unchanged) and it does not name the batch: an aborted generation is indistinguishable from an empty one at the caller, and on the **admin regeneration** path it is worse than silent — `doRegenerateForBatch` persists a `-- No changes detected` artifact and `PluginHistoryService` then supersedes the original, so an abort there replaces a good generation with an empty one (pre-existing, both call sites tracked as **#181**). Since it is the only signal, `init()` also **registers the counter at zero** — the `DeltaMetrics`/`delta.checkpoint.builds.aborted` treatment, so an alert can predate the first occurrence; the name is unchanged, but `/actuator/prometheus` now carries the series from startup rather than from the first abort. Five generation-path tests stub the reading (1/10/80/81/100 against thresholds of 0/80/100) instead of observing the real heap, and three pin the arithmetic itself: the ceiling at 79.01%/80.00%/80.01%, the clamp at `used == max` and `used > max`, and 0 for an undefined maximum. Left undone deliberately and filed as **#185**: the key is still accepted unvalidated, so a mistyped `800` disables the guard and a negative value aborts every generation — silently, by way of #181. No REST, gRPC, DTO, migration, configuration-**key**, metric-**name**, S3-key or frontend change. See `docs/020-sql-generation-optimization.md`.
- hold-connection-across-s3: A HikariCP connection is no longer held across S3 (or a 120 s semaphore wait) at the three call sites the pool audit named (issue #164, folding **#176**). `DeltaEgressService.egressNextPending` and `DeltaSqlQueueService.processNextPending` drop their wrapping `@Transactional`; the claim query and the mark write are the repository's short transactions, and S3 runs with nothing open. A crash between them leaves the row pending and the sweep retries — the same keys are overwritten. `generateSqlForBatch` acquires the semaphore *before* any transaction and **throws** if one is already open, so the 120 s wait cannot pin a connection and the hold cannot return silently. `SqlGenerationPersistence` is the proxied home of `loadBatchData` / `saveGenerationRecord` / `loadBatchDataForRegeneration` — they were `protected` and self-invoked, so their `@Transactional` was inert. `ParquetExportFileService.listFiles` queries the catalog through `ParquetExportCatalogQuery` (`@Transactional(readOnly=true)`) and only then probes S3; a row is still dropped only on a **known** absence (#157) and dropped candidates still advance the cursor. Both queue workers move from `Hold.LONG` to `Hold.SHORT` in `BackgroundConnectionDemandTest`; the floor beside `maximum-pool-size` is now `4 long ticks + 2 request reserve = 6` against the unchanged 10. The #171 audit-listener exception is untouched. No REST, gRPC, proto, DTO, migration, configuration-key, metric, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("No S3 inside a queue worker", "The connection pool is smaller than the threads that can ask it for a connection").
- test-profile-sweep-cadence: A newly added queue-drain sweep can no longer keep production cadence under the `test` profile unnoticed (issue #167, the hole #159 closed for one key). `ScheduledTaskTestProfileCadenceTest` sits beside the #146 inventory: every `@Scheduled` interval whose placeholder ends in `sweep-ms` must be **declared** in `application-test.yml` at ≥ 1 h (inheriting a coincidentally-slow production default is not enough — that is how `plugin.sql-generation.delta-sweep-ms` stayed at 60 s for the life of 026), every tick whose effective test-profile period is shorter than that hour is on an explicit allowlist with a reason, and every `*sweep-ms` task that still fires at context refresh (`initialDelay` 0 / unset) is on a second allowlist. The two remaining sub-hour ticks are hardcoded and so cannot be slowed from YAML — `BatchTimeoutScheduler` (`cron 0 */5 * * * *`) and `DeviceAuthorizationService` (`fixedRate` 300000) — and are allowlisted: the first only UPDATEs batches already past `batch.timeout.minutes` (test-data seeds `IN_PROGRESS` at `CURRENT_TIMESTAMP`), the second is a bulk UPDATE of expired `device_authorizations` that `test-data.sql` does not seed. Two property-backed ticks that *could* be slowed were: `delta.ingestion.staged-sweep-millis` and `provisional-sweep-millis` (5 min / 15 min) plus an explicit `delta.parquet.scratch-orphan-sweep-ms: 3600000` so a later cut of the production default cannot restore a fast tick. **No production default moved** — `plugin.sql-generation.delta-sweep-ms` stays 60000; an `initialDelayString` on the three queue workers would delay the crash-recovery pass by 60 s and is deliberately not added. The residual is still one drain per cached context at refresh. No REST, gRPC, DTO, migration, S3-key or frontend change.
- checkpoint-fold-heap-bound: The checkpoint path's first bound is heap, and it is now a refusal rather than an `OOMKilled` (issue #152, raised reviewing #151). #112 and #126 put the per-table snapshot and the reload frame on disk and #138 set the deployed ceilings below the volume, but the two consumers scaling with a **site's row count** were still in heap, so on a 2-3Gi pod the disk ceilings were never what a growing site reached first. **Three copies were removable, one was not.** `S3CheckpointStorage.downloadFrame` read the gzipped frame into a `byte[]` that `ChangelogCodec.parse` expanded into a `List` of every record in the site, and `CheckpointService.materialize` collected every new segment's records into a second list before one `ChangelogFold.fold(seed, ...)` call whose first act is `deepCopy(initial)` — four full-site copies at the peak, of which the deepCopy (a second whole fold, live at once) is the one the ticket's own description missed. `openFrame` now returns an `InputStream`, the mirror of the file-streamed `uploadFrame` since #126, and new `ChangelogFold.apply(state, record)` folds one record **in place**, so frame and segments are folded as they arrive and each record is dropped immediately; `fold(initial, records)` survives as a **test-only** convenience (no production caller — it is the shape this ticket removed). Peak: ~4 copies -> 1. **What remains is the fold itself**, which is why the second half is a ceiling: `delta.checkpoint.max-fold-bytes` (`DELTA_CHECKPOINT_MAX_FOLD_BYTES`, **0 = auto = half the max heap**) aborts the build with `FoldTooLargeException`, an ERROR naming site and key, and `delta.checkpoint.builds.aborted{reason=fold_too_large}` — a fourth value on #153's meter, correctly, since a site's history does not shrink on its own and every following tick ends identically with retention frozen. Nothing durable is written: the fold precedes the frame upload, the build's first side effect since #153. Three decisions to weigh: **the unit is estimated retained heap, not serialized bytes** (`ChangelogFold.estimatedRetainedBytes`, a coarse per-row object-graph figure) — `delta.ingestion.max-session-bytes` counts wire bytes on an assumed 3-5x ratio, which does not transfer to a fold that duplicates key columns and re-parses column names per row (~20x for narrow rows); **the budget is derived, not declared beside the deployment** (the opposite of #138, and stated: a process cannot see its scratch volume but always sees its `-Xmx`), so no ConfigMap change and `ParquetScratchCeilingBudgetTest` is untouched; and **half rather than the quarter capacity planning asks for** (review round 2) — the `2 x` plus live ingest says a quarter, but this is the last line before an OOMKill and its refusal is permanent, and since the seed path used to hold two to three full-site copies a site building successfully *today* can have a fold near half the heap, which a quarter would have refused on the first tick after the change that made its build cheaper. The running total costs one addition per record (`apply` returns the delta; the UPDATE branch charges only the difference between the two data maps, the key map being the same object). A build logs its **peak** at DEBUG, WARNs at **75%** and records new **`delta.checkpoint.fold.bytes`** (summary; an aborted build and an idle visit are deliberately absent), so the band below the ceiling can carry an alert — #153's reasoning for the abort counter. The ceiling is **per build, not per process**: two concurrent folds at 45% each still exhaust the heap, the heap twin of #150, filed as **#178**. **Off-heap or spillable folding is deliberately not attempted** — the ticket's middle option and the one that would have made this a rewrite; this is its stated interim. Review also fixed: an abort mid-frame recorded `download_frame=0`, a failed `GetObject` recorded a zero sample, `foldFrame`'s `IOException` catch was unreachable for the failure it named (the codec wraps every read/parse failure into an `UncheckedIOException` naming neither site nor key — both, plus `RuntimeException` for the SDK's short-body `SdkClientException`, are now re-thrown as `CheckpointStorageException`; the segment path gained the same naming), and `ChangelogSegmentService.forEachRecord`'s `finally` **replaced** an in-flight exception when closing a partially consumed stream failed — exactly what an aborted fold produces — so it suppresses instead. Meter notes: `phase=download_frame` keeps its meaning through `TimingInputStream`, `phase=fold` additionally covers the seed frame's fold (values move, name and tag do not). No REST, gRPC, proto, DTO, migration, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("The first bound is heap", Metrics).
- s3-presence-tristate: A read denial and an absent object are two different answers again, at the call site that acts on them (issue #157, filed reviewing #154, made durable by #149). `S3CheckpointStorage.exists` returned `false` for a genuine 404 and for a 403 alike. The 404-as-403 half is correct and stays — HEAD answers 404 for a missing key only with `s3:ListBucket`, and without it S3 hides existence behind a 403 — but a blanket read denial on keys that *do* exist answers 403 too, so one IAM or bucket-policy change made the frame read as absent for every site in the same tick and tripped `delta.checkpoint.builds.aborted`, whose contract is "aborts that do not repair themselves". **#149 raised that from noisy to irreversible**: it decides `history_gone` by the same call, spends one `checkpoints.materialize_attempts` per tick, and after `DELTA_CHECKPOINT_MAX_MATERIALIZE_ATTEMPTS` (5) nights a segment-less site is named by neither work-list query and does not recover when the permission does. New `presence(String)` → `PRESENT|ABSENT|UNKNOWN`, with the probe a **one-key `ListObjectsV2`, not the ranged `GetObject` the ticket proposed** (review correction, and the crux): AWS applies the same existence-hiding rule to `GetObject` as to `HeadObject`, so a ranged read answers 403 for a missing key on exactly the deployment that needs resolving and every absence would degrade into `UNKNOWN`. `ListObjectsV2` is a bucket action with no such rule, and the application requires `s3:ListBucket` anyway (site wipe #118/#122, nightly batch retention #100), so the probe is decidable wherever it can run; the result is matched on the exact key, since a prefix listing also returns longer siblings. `CheckpointService` **ends the build** for an unknown frame presence — nothing folded, uploaded, saved or counted, no attempt spent, retried next tick, deliberately not on `builds.aborted` — and **throws** (`FramePresenceUnknownException`) rather than returning an empty fold, the same reasoning #162 used for shutdown: `DeltaCheckpointRebuildService` would otherwise log "completed" and spend the durable `rebuild_requested` flag on a build that never ran; it now logs an ERROR instead, but still **releases** the flag (round 2: a shutdown implies the restart that re-drives it, an incident does not; the nightly tick calls `buildCheckpoint`, never `rebuildFromFrame`; and `requestRebuild` short-circuits while the flag is set, so holding it would block the retry), and `CheckpointScheduler` logs the skip apart from a failure. The `s3:ListBucket` premise is **checked at startup** — one `ListObjectsV2` on `ApplicationReadyEvent`, logged confirmed or ERROR naming the grant, without failing the context; round 3 aimed it at the `checkpoints/` prefix (a grant with an `s3:prefix` condition would 403 at the bucket root and cry wolf on every pod start) and gave it a 5 s `apiCallTimeout`, since a ready listener runs before Boot publishes readiness and the SDK default 30 s x 3 would stall a rollout. The deployed task role does grant it (`deploy-script/template-1763397226530.yaml`), so HEAD answers 404 for a missing key there and the 403 path is genuinely rare. Follow-up **#176**: the Parquet Export listing used to probe S3 inside its read-only transaction (sibling of #164; folded into #164 and closed). New counter **`delta.s3.read-denied`** (registered in `S3CheckpointStorage` over an injected `MeterRegistry`, the `CheckpointGivenUpMetrics` shape) counts the **unresolved** denial only — which is why the ticket's `delta.s3.head-denied` name was not used. `deltaExists`/`frameExists` → `deltaPresence`/`framePresence`; `exists` stays as `presence == PRESENT` for the integration suite. Parquet Export drops a delta row only on a **known** absence. The `lossy_refold` caveat is removed rather than reworded in the guide and in `DeltaMetrics.checkpointBuildAborted`. Proven against LocalStack for the half a mock cannot (the probe tells a real object from a missing one and from a prefix sibling), with only the denial injected via `DelegatingS3Client`, since LocalStack community enforces no IAM. No REST, gRPC, proto, DTO, migration, configuration-key, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("S3 will not say", Metrics), `docs/parquet-export-plugin-guide.md`.
- checkpoint-table-verdict: A per-table checkpoint failure is bounded when deterministic and not recorded at all when it is the process ending (issue #149, folding **#162**) — one decision in `CheckpointService`, pulling opposite ways, which is why the two halves could not be split. **Bounded in attempts, not seconds:** V53 adds `checkpoints.materialize_attempts` + `last_materialize_failure_at` (partial index on the null-key side); a row that ends a build without a snapshot spends one attempt, and at `delta.checkpoint.max-materialize-attempts` (`DELTA_CHECKPOINT_MAX_MATERIALIZE_ATTEMPTS`, default 5) it leaves the nightly rematerialize (#128) and stops naming its site on the tick's work list (#137). Attempts because the retry runs from a once-a-night cron — a delay could only express itself as skipped nights, and a counter survives a restart without a clock. Only the **dedicated** retry is bounded: a site with new segments is visited for them and the incremental build writes every table in its fold regardless; a failure leaving a valid last-good key spends nothing. New gauge **`delta.checkpoint.tables.given-up`** (`CheckpointGivenUpMetrics`) is the standing signal replacing the nightly alarm, without which "retried forever" would have become "silent forever"; four things re-arm a row (schema + next incremental build, `POST .../delta/checkpoints/rebuild`, re-baseline, wipe). **The state with no exit at all** was a table whose last row was `DELETE`d: it stays in the fold for the build that sees the deletion but `CheckpointFrame` emits nothing for it, so the next frame omits it and both snapshot passes (which iterate the fold) can never reach it, while the row survives and names its site nightly — now **deleted** by the build that notices — after it wrote its own tables and never all of them, since `CheckpointFileQueryService` reads "no checkpoint rows" as "not a Delta site yet" and would serve pre-Delta CSVs as the baseline (sparing them re-opened the hole one review round later, because the per-table settle lives inside the snapshot loop an empty fold never enters — such a site is now settled site-wide instead); its object joins the orphans under `checkpoints/{siteId}/` (#118, #160). Third state (from #148's round-2 review): a frame that is gone with **no segments** raised "refusing lossy refold" nightly, wrong in kind — it now has its own message and `delta.checkpoint.builds.aborted{reason=history_gone}` and a scheduled build spends an attempt on every retryable row, which drains it (a forced rebuild re-arms them instead — the documented recovery must not exhaust the retry it restores), while `lossy_refold` keeps its meaning where segments survive. The drain is durable where the old alarm self-healed, and `exists` reads a 403 as absence by design, so a multi-night IAM outage retires those rows: accepted and documented, #157 fixes it at source. **Part 2 (#162) is the opposite verdict:** `ContextClosedEvent` is published before the singletons are destroyed, so a build running through a rollout calls a closed `S3Client`/`HikariDataSource` and used to have that recorded — `s3_key_parquet` detached on the advancing seq, 404 until the next rematerialize. New `shared/lifecycle/ApplicationShutdownSignal` (one-way, set by the event and therefore before anything closes) is checked before the frame upload, between tables and in the per-table catch; the build ends with last-good keys, pointer and counters untouched, and `CheckpointScheduler` stops walking sites. Deliberately not on `delta.checkpoint.builds.aborted` (that meter is for aborts that never repair themselves) — except on the forced path, which has only its durable `rebuild_requested` flag rather than the nightly work list, so `DeltaCheckpointRebuildService` leaves the flag set and `resumePendingRebuilds()` re-drives it after the restart. Fourth: the "anything to rematerialize?" probe moved before the frame download and fold, and reads *retryable* rows; #137's "a fully materialized site is not visited" is pinned. No REST, gRPC, proto, DTO, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("When is a per-table failure the table's verdict?", Metrics).
- sql-generation-test-isolation: The two plugin SQL-generation integration classes assert on the generation they produced instead of sampling every generation a site has (issue #159, folding #163). `plugin_sql_generations` is never named by `test-data.sql` — it is emptied only as a side effect of three `ON DELETE CASCADE`s, for the accounts and sites its `LIKE` filters match, and only at the instant the script runs — so `findBySiteId(SITE)` + `hasSize(n)` + `get(0)` counted rows no test method owns. The same line was seen failing **both ways** ("was 2" when something else wrote for the site during the method, "was 0" when the test's own row was not visible yet), so narrowing the query alone is not the fix: assertions now name the source batch (`findBySourceBatchId`, unique) **and** wait for it with awaitility; where `hasSize(1)` stood in for "the baseline batch produced none" that is said directly and scoped, and negative assertions hold for half a second instead of sampling once. `BitBiDeltaSqlIntegrationTest` keeps the day-wide `findBySiteIdAndCreatedAtAfter` call its `/sql-changes` ordering assertions are about and filters it to the batches the method seeded; `SqlGenerationIntegrationTest`'s `findAll()).isEmpty()` became a test of the guard that actually exists — two review rounds went into it, and the finding that mattered is that **no** assertion about a generation can pin `PluginEventDispatcher`'s early return: since 026 `BitBiPlugin.execute` only calls `DeltaSqlSweepWorker.wake()` on BATCH_COMPLETED, and the generation comes from `DeltaSqlQueueService` draining segments, so a site without segments produces none regardless. The observable that carries it is `last_used_at` (stamped only after a dispatch executed the plugin), so the test gives the second account a **deactivated** activation and asserts the stamp stays null. The queue's own inactive-activation branch stays untested — **#175**. The widest single change is one line of `application-test.yml`: `plugin.sql-generation.delta-sweep-ms: 3600000`, the slow-sweep treatment `delta.egress.sweep-ms` and `delta.batch-parquet.sweep-ms` already had and 026 never gave this queue — at 60s the tick fired in every cached Spring context for the whole run and `DeltaSqlQueueService.processNextPending()` renders inside its transaction (S3 included), so a finished class's context could hold row locks on `changelog_segments` while the next class's `@Sql("/test-data.sql")` deleted those rows, which is the `ScriptStatementFailedException` that took two follow-on methods down with the first. The explicit `DeltaSqlSweepWorker.wake()` (BATCH_COMPLETED, reinit) is untouched. It does not close the window entirely and the key says so: `@Scheduled(fixedDelayString=…)` has no initial delay, so every context still drains once at creation — the annotation-level fix and the missing-key guard are #167. `clearAppSettings()` moves to `AbstractIntegrationTest` and is joined by `clearPluginSqlGenerations(UUID...)`, which deletes **by site** rather than table-wide (an unqualified DELETE takes exactly the locks this ticket is about), called in both `@BeforeEach`es and pinned in the #119 leftover-then-clear shape — whose own site assertions are by content, not by count, since a guard test must not re-introduce the shape it retires. The eight same-shaped assertions in `PluginHistoryIntegrationTest` sit inside `@Disabled` nested classes and were left alone; its live `Should not audit a regeneration that rolled back`, red on a PR touching no plugin code, is a different defect (`plugin_audit_logs` by account, and the interesting hypothesis is an audit surviving the caller's rollback rather than isolation) and stays out of this window as **#172**. Test-only — no production code, REST, gRPC, DTO, migration, production configuration-key, metric, S3-key or frontend change.
- hikari-pool-sizing: `spring.datasource.hikari.maximum-pool-size` **stays 10** and now says why (issue #161); what was missing was the derivation and a guard, not the number. `BackgroundConnectionDemandTest` is that guard, wider than #146's, where the scheduler pool is only one term. The ticket's own list was an undercount — not `6+2+2+2` but **32** threads, because `pluginExecutor` (10), `pluginExecutionExecutor` (8), `deltaRebuildExecutor` (1) and the `batch-parquet-lease` renewer (1, neither a bean nor a config key) hold connections too, and both request layers are **unbounded** (virtual-thread-per-request; grpc-java's default cached pool, since `GrpcServerConfig` never calls `.executor(...)`). **"Cover the peak" was therefore never available**: 32 x seven pods is a quarter of a thousand connections. A pool smaller than its callers is safe because **background work does not hold one connection while waiting for a second** — the shape that turns a shortage into a deadlock instead of a delay — so a thread that cannot get one waits 30 s and runs again on its next tick (`CheckpointEpochGuard` runs under a non-transactional build, `CheckpointRecordedEvent` is published outside the guard's transaction). **Two exceptions exist, and review corrected a first draft that claimed none**: `PluginAuditEventListener` is `REQUIRES_NEW` *and* `AFTER_COMMIT`, so a saturated `pluginExecutor` makes `CallerRunsPolicy` run it inline on a publishing thread that still holds its connection, released in `afterCompletion` not `afterCommit` (**#171**; the misreading is that `PluginAuditService`'s own methods are `REQUIRED` — the listener is not), and the delta-SQL worker waits on a semaphore whose permit holders need this same pool (part of **#164**). Both are timed, and documented rather than asserted away. Two bounds: a **floor** over consumers that pin a connection across S3 I/O instead of releasing it between statements, and a **ceiling** from the cluster, since the pool is per replica and `max_connections` is not and cron fires on every replica at once — `(maxReplicas 6 + maxSurge 1) x 10 = 70`, +10 for `superuser_reserved_connections`/psql/migrations/exporters, against PostgreSQL's default 100. **The floor's scheduler term is four, not six**, and that correction is why the number did not move: it reserves for the four ticks `ScheduledTaskInventoryTest` classifies `Cost.LONG` (now exported, so adding one tightens both derivations), not for six threads — counting the pool would repeat the conflation of "holds a thread" with "holds a connection" this audit exists to undo. `4 + 2 (egress) + 2 (delta-sql) + 2 for requests = 10` at the time; **#164** later took the two workers out of the floor (`4 + 2 for requests = 6`). **Raising it was rejected as the one dangerous option**: the 100 is an assumption (`DB_URL` comes from a secret; dev and stage reach `(3+1) x pool` each if they share a server), no `hikari_connections_pending` observation exists, and overshooting gives `FATAL: sorry, too many clients already` on every replica. The ceiling does allow 12 at the default, so the bounds leave a window; the runbook (read `SHOW max_connections`, record it, raise `DEFAULT_MAX_CONNECTIONS`) sits beside the key. The test discovers the inventory three ways — every `@Bean` returning an `Executor` (re-invoking each zero-arg factory to read the declared `maxPoolSize`, failing rather than skipping on a shape it cannot read), every `max-concurrent` property, and every pool constructed in `src/main/java` — and reads the cluster inputs from every manifest, selecting HPAs by `kind`/`scaleTargetRef` rather than filename, with a percentage `maxSurge` failing outright. Filed rather than folded in: **#164** (`DeltaEgressService.egressNextPending` and `DeltaSqlQueueService.processNextPending` are `@Transactional` around S3 round trips, the second around a 120 s semaphore wait; `SqlGenerationService.loadBatchData`/`saveGenerationRecord` are self-invoked so their `@Transactional` is inert) and **#165** (`comparisonExecutor` is a dead bean). **No value changed anywhere** — docs, one new test, two shared helpers on the old one. See `docs/delta-client-v2-guide.md`, `README.md`.
- scheduler-pool: `@Scheduled` runs on a pool this application declares rather than on whatever Boot's auto-configuration picked (issue #146). `SchedulingConfiguration` builds the `taskScheduler` bean from Boot's `ThreadPoolTaskSchedulerBuilder`, sized by the standard `spring.task.scheduling.pool.size: 6` (`SPRING_TASK_SCHEDULING_POOL_SIZE` overrides). **Setting that key alone would have changed nothing**: with `spring.threads.virtual.enabled=true` Boot builds a `SimpleAsyncTaskScheduler` and the key configures a builder whose product is never used — the bean is what makes it live. The diagnosis needed correcting too: under virtual threads cron and fixed-rate ticks are handed off to a fresh virtual thread, so the 02:00 checkpoint build was already isolated; what shared one thread were the eight **fixed-delay** ticks (Spring runs those on the scheduler thread by design), the load-bearing scratch sweep of #141 among them — and the whole arrangement hung on a flag nobody would connect to scheduling, since turning virtual threads off drops everything to one thread. Six is asserted, not chosen: above the four tasks that can hold a thread for minutes (checkpoint build, retention cleanup, orphaned-provisional sweep at 500 segments, batch timeout sweep after a backlog), below `hikari.maximum-pool-size` (10) — a bound on the scheduler alone, not on total background demand, which is #161 above. `ScheduledTaskIsolationTest` proves a blocking fixed-delay tick and a blocking cron tick each leave a neighbour running (and pins the auto-configured scheduler's serialization); `ScheduledTaskInventoryTest` fails when a `@Scheduled` method is added, removed or moved — it immediately found two the ticket's list of eleven missed (`DeltaIngestionService#evictStaleStagedSessions`, `#sweepOrphanedProvisionalSegments`, spelled out fully and so invisible to a grep), for fifteen tasks counting `BatchRetentionScheduler`'s programmatic trigger. The audit found nothing unsafe beside the others; the only new pairing (the two provisional-segment deletes) is one the base deployment's two replicas could already produce. A pool also stops a periodic task overlapping itself, and changes what a rollout does to a running one — so the bean fixes three shutdown settings in code: daemon threads, not interrupted on context close (as they were as virtual threads), and the queue of not-yet-due ticks dropped (a plain shutdown runs queued delayed tasks, and every cron tick is one, so the executor would otherwise live until the monthly partition job came due) — plus a small subclass that shuts the executor down on `ContextClosedEvent`, since waiting for tasks opts out of the early-stop signal and `BatchRetentionScheduler`'s programmatic cron, cancelled by nothing, could otherwise start against a closed `DataSource` (`shutdownNow()` would make `CheckpointService` catch the interrupt per table and **detach** that table's snapshot key, leaving a 404 until the nightly rematerialize). Virtual threads stay on for the web layer; they never reached `@Async` (an `Executor` bean per site made Boot's virtual-thread `applicationTaskExecutor` back off). New `executor_*{name="taskScheduler"}` metrics appear (Boot binds a `ThreadPoolTaskScheduler`, it did not bind the `SimpleAsyncTaskScheduler`); `executor_queued_tasks` there means "not yet due", not a backlog. No REST, gRPC, DTO, migration, S3-key or frontend change. See `docs/delta-client-v2-guide.md`.
- frame-first-checkpoint: The checkpoint reload frame is written before the per-table snapshots it gates, and a frame that cannot fit its ceiling is counted (issue #153, reachable in production since #138 lowered the deployed ceilings onto the volume). `CheckpointService.materialize` serialized the frame *after* every table's Parquet had been written, uploaded and saved at the new seq — yet the frame is the one artifact that cannot be skipped, so crossing `delta.checkpoint.max-frame-temp-bytes` ends the build. Crossing it is **deterministic for the same fold**, so the 02:00 tick repeated the abort nightly and each repeat had already paid for a full set of per-table uploads the pointer never adopted: a `checkpoints` row is one per `(site, table)` with a single key, so the previous seq's objects were unreferenced as soon as the next build wrote its own, and nothing but a site wipe sweeps `checkpoints/{siteId}/` (#118) — one orphaned generation per night. The frame now goes first, so an abort costs nothing durable, and it is uploaded and **deleted before the snapshot loop** rather than held open across it, because the deployed budget is `2 x max(table, frame)` — one file per build path, not one per artifact (#131/#138). New counter `delta.checkpoint.builds.aborted{reason=frame_too_large|lossy_refold}`, registered at zero from startup so an alert predates the first occurrence; the two tag values are the aborts that **do not repair themselves** (the second is the pre-existing "refusing lossy refold" throw, equally permanent and until now equally invisible), while a transient scratch/S3 failure and a build discarded because the history was replaced (#136/#142) are deliberately absent. Caveat documented in the meter's Javadoc and the guide: `S3CheckpointStorage.exists` treats a **403 as absence** by design, so a read outage trips `lossy_refold` on every pruned-history site at once — many sites in one tick is a permissions incident, one site alone is real; distinguishing them at source is **#157**, filed from this review. `delta.seq.lag` is the companion series and the per-table `delta.checkpoint.tables.unmaterialized` is untouched (this one is the whole site's pointer, and with it retention). **Deliberately no backoff and no UI surface**: the retry is now free in storage terms and suppressing it needs per-site state the abort by design does not write — the same state #149 must decide on for its per-table twin. A repeat does still cost: retention stopped, checkpoint snapshots frozen at the last successful seq for Bit BI / Parquet Export / the UI (stale, never wrong — the nightly rewrite that used to refresh them is exactly the write that orphaned a generation), and a detached table left unrepaired because the #128 rematerialize only runs on the idle `RETRY_MISSING` pass. `CheckpointEpochGuard` gains `requireEpoch(siteId, epoch)` — the same row-lock check with nothing to write — called once **before** the frame, because writing and PUTting a multi-GiB frame is the longest stretch of a build that touches no row and putting it first would otherwise have moved the build's first contact with the `site_sync_state` lock to *after* it (a stalled pre-wipe PUT landing after a new-epoch build wrote the same seq would overwrite a fresh frame with the discarded fold — the resurrection the guard exists to stop). The lock is not held across the S3 call. The residual window stays and is pinned by `leavesAnOrphanFrameWhenTheWipeCommitsAfterThePreCheck`: a wipe committing after the check leaves the frame object too — the same litter #122's cut-off spares, so a second wipe collects it (a sweeper for that prefix is **#160**, sibling of #158); harmless not because the new epoch cannot reach that seq (a wipe resets the client's counters, so it can, and then overwrites it) but because a build only ever seeds from the frame at `last_checkpoint_seq` and `uploadFrame(N)` always precedes the `recordCheckpoint(N)` naming it. `Files.createDirectories` moved into `prepareScratchDirectory()`, shared by both paths. No REST, gRPC, DTO, migration, configuration-key, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("A frame that does not fit", Metrics).
- ingestion-commit-no-s3: The ingestion commit performs no S3 I/O while holding database locks (issue #147, raised reviewing #142). `DeltaSessionCommitService.commit` was `@Transactional` and called `ChangelogSegmentService.persist`, so the segment `PutObject` ran inside the transaction, holding every row lock and a HikariCP connection for the length of a multi-second upload — and since #142 that includes the `site_sync_state` row `DeltaRebaselineService.reset` locks as the commit's first statement. `ChangelogSegmentService` now splits into `prepare(...)` (serialize + upload, returns `PreparedSegment`) and `persistPrepared`/`persistPreparedProvisional` (the row); `DeltaSessionCommitService` keeps its API but becomes a non-transactional orchestrator, and the unchanged one-transaction body moved to a new `DeltaSessionCommitTransaction` bean (separate bean because a `@Transactional` method invoked on `this` is not proxied). `prepare` throws if a transaction is active, so the hold cannot come back silently; `persist`/`persistProvisional` remain as the composed pair for fixtures. #142's lock-before-delete ordering and the `afterCommit` object deletes are untouched. Rollback leaves an unreferenced object, as before the change (nothing compensated the upload then either), but the window is wider — a failure inside `reset` can now strand a full-size snapshot tail and nothing sweeps `delta/{siteId}/segments/`: filed as **#158**, and deliberately not fixed with a compensating delete, which would destroy a live segment when the exception comes from an `AFTER_COMMIT` listener. Pinned by a test, as is `isActualTransactionActive() == false` at the real `PutObject`. No REST, gRPC, proto, DTO, migration, configuration-key, metric, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("No S3 inside the ingestion commit").
- split-scratch-ceilings: The checkpoint scratch ceiling is two keys, and the deployed values sit below the volume so the app refuses before kubelet evicts (issue #138). Since #126 one key governed two files with opposite failure semantics: an oversized per-table snapshot is skipped (`delta.checkpoint.tables.unmaterialized{reason=parquet_failed}`, repaired by #128's rematerialize), an oversized reload frame **ends the build** because it is the next incremental seed — so the key had to be set for the harsher of the two and #131 left all ceilings at 10 GiB above its 6Gi `parquet-scratch` `emptyDir`, making a kubelet **eviction** the first thing that happens. New `delta.checkpoint.max-frame-temp-bytes` (`DELTA_CHECKPOINT_MAX_FRAME_TEMP_BYTES`) bounds the frame alone and, unset, inherits `delta.checkpoint.max-temp-bytes` (10 GiB by default), so an unset key behaves as before even for an operator who had lowered the single key; `delta.checkpoint.max-temp-bytes` keeps its per-table meaning and `delta.batch-parquet.max-temp-bytes` keeps its name, default and per-file scope. The application **defaults did not move** — a process cannot know how big its scratch directory is, so the deployed values live beside the volume in `k8s/base/configmap.yaml` (the split #141 used for `scratch-private-to-pod`), and they are the sizing note's worst case solved for 6Gi with a gigabyte kept free (restart residue; kubelet acts on *exceeding* the limit): `2 x max(table 1Gi, frame 1.5Gi) + max-concurrent 2 x batch 1Gi = 5Gi <= 5Gi`. `ParquetScratchCeilingBudgetTest` recomputes it from the manifests, requires the frame ceiling to be the wider of the two, fails closed if the temp dirs and the mount drift apart, and fails if an overlay redefines any side. The batch term assumes one claimed table per build, so it is a floor on the guarantee, not the budget: a real build opens one file per claimed table, which only a directory-wide reservation can bound — filed as **#150**, not folded in. None of the three refusals repairs itself when the artifact is deterministically oversized: a table is skipped *and* detached (404s, retried nightly — #149), the frame aborts the build and freezes retention (**#153**, since fixed the orphaned-generation half and added `delta.checkpoint.builds.aborted`; the freeze still needs the key raised), a batch artifact is ABANDONED on the first attempt (raise the key + admin requeue). Raise the frame ceiling first (two GiB of volume per GiB). No REST, gRPC, DTO, migration, metric, S3-key or frontend change. See `docs/delta-client-v2-guide.md` ("Sizing note").
- checkpoint-tick-work-list: The nightly checkpoint tick visits the union of the sites named by `changelog_segments` and the sites with a checkpoint row whose `s3_key_parquet` is null (issue #137). `CheckpointScheduler` walked the segment list alone, so a site pruned to nothing (`delta.retention.audit-window-segments=0`, or a table detached for longer than the default window of 20) was never revisited — even though since #128 a build rematerializes a detached snapshot from the frame with no segments at all. New `CheckpointRepository.findSiteIdsWithUnmaterializedCheckpoints()`; having checkpoints is deliberately not a reason to visit, only having an unmaterialized one is, and the set de-duplicates so a site on both lists is built once. `CheckpointService` untouched. No REST, gRPC, DTO, migration, configuration-key, metric, S3-key or frontend change. See `docs/delta-client-v2-guide.md`.
- scratch-pod-private-sweep: `ParquetScratchOrphanSweeper` also deletes scratch older than the running JVM where the directory is declared pod-private (issue #141). Since #131 the deployed scratch is an `emptyDir` with a `sizeLimit`, cleared only when the *pod* goes away, so a liveness/OOM kill mid-build parked one `batch-parquet-*` per claimed table on the volume for the full 4 h age window while the lease-expired claim allocated another set — and the penalty for filling it is a kubelet eviction. New key `delta.parquet.scratch-private-to-pod` (`DELTA_PARQUET_SCRATCH_PRIVATE_TO_POD`, default **false**, `"true"` in `k8s/base/configmap.yaml`) makes the cutoff the **later** of `now - age` and this JVM's start (truncated to whole seconds, since mtime can be second-resolution). The bound is the JVM start rather than "the first tick" because `resumePendingRebuilds()` can overlap it — an unconditional startup sweep would race a live writer. Default false keeps #127's rule intact: on a shared volume a file older than this JVM can belong to a live sibling, and the lease is not a bound on file age either way, so lowering the age globally is still not the fix. The reference is `ProcessHandle.current().info().startInstant()`, not the bean's construction, and startup logs the mode and the directories. A test parses both base manifests and enforces the one direction that is a safety property — flag set ⇒ both temp-dir keys name `/scratch/parquet` and the volume behind it is an `emptyDir` — so turning the flag off stays available as a rollback. The "at most one sweep interval" bound assumed the tick runs when it is due, which #146 made true by pinning the scheduler (see scheduler-pool). No REST, gRPC, DTO, metric, S3-key, migration, or frontend change.
- checkpoint-baseline-epoch: The checkpoint epoch guard covers a **re-baseline** as well as a wipe, and the event published after a build can no longer act on a history that is already gone (issue #142, folding #143). `DeltaRebaselineService.reset` deletes every `checkpoints` row and zeroes `last_checkpoint_seq` inside the FULL_SNAPSHOT `SessionEnd` commit, yet must leave `generation` alone — that is the wire epoch (035). Keyed on `generation` the guard saw nothing, the build restored the pre-re-baseline pointer, and the next build then seeded the fold from the **discarded** baseline's frame (`reset` leaves it in S3): rows deleted at the source reappeared in every checkpoint Parquet, silently. V52 adds `site_sync_state.baseline_epoch`, moved by a wipe **and** a re-baseline and never sent to the client; the guard compares the **pair** (`generation`, `baseline_epoch`), because neither subsumes the other during a rolling deployment — an old pod bumps `generation` alone. `CheckpointService.run` reads the sync state **before** the segment list (the other order let a reset committing in between pair the old data with the new epoch, so every guarded write was approved), and `reset` takes the `site_sync_state` row lock before it deletes anything. `CheckpointRecordedEvent` carries the epoch and `clearWipePending(siteId, generation, baselineEpoch)` scopes the take, closing #143 without the self-deadlock that publishing inside the guard transaction would cause (`DeltaWipeReinitListener` is synchronous + `REQUIRES_NEW`). Follow-up: #147 (the ingestion commit holds locks across the segment S3 upload). No REST, gRPC, proto, configuration-key, metric, S3-key or frontend change. See `docs/delta-client-v2-guide.md`.
- checkpoint-wipe-serialization: A checkpoint build that overlaps a site history wipe is discarded instead of restoring the epoch it was built for (issue #136, the row-side half of #122). `CheckpointService.buildCheckpoint` is non-transactional and runs from both the cron scheduler and the forced rebuild, so its writes could land after the wipe committed and restore a pre-wipe `last_checkpoint_seq`; retention then pruned the new epoch's segments as "below checkpoint" and the next build refused the lossy refold. `CheckpointEpochGuard.inEpoch(siteId, generation, write)` runs each build write (the `checkpointRepository.save` paths and `recordCheckpoint`) in a short transaction that takes the `site_sync_state` row lock the wipe holds and re-checks `generation`; a refusal escapes the per-table catch and ends the whole build with an empty fold. No S3 traffic inside the lock. No REST, gRPC, DTO, migration, configuration-key, metric, S3-key or frontend change. See `docs/delta-client-v2-guide.md`.
- parquet-scratch-budget: The deployment declares how much local disk the file-backed Parquet writers may use (issue #131) — manifests and documentation only, no application code. The backend container mounts a `parquet-scratch` `emptyDir` (`sizeLimit: 6Gi`) at `/scratch/parquet`, `DELTA_CHECKPOINT_TEMP_DIR` / `DELTA_BATCH_PARQUET_TEMP_DIR` point at it via `k8s/base/configmap.yaml` instead of the unbounded writable layer, and the container declares `ephemeral-storage` request == limit == 8Gi (6Gi scratch + ~2Gi logs/writable layer; Autopilot caps a pod at 10Gi). The request is what makes the scheduler reserve disk at all. The overlays need no patch: `dev`/`stage` patch `resources` through a strategic merge over maps, so the base `ephemeral-storage` survives (verified by rendering all three). `*_MAX_TEMP_BYTES` stay at 10 GiB and stay per-file, so the volume is the binding constraint and the failure mode is a kubelet **eviction**, not a graceful per-table skip — splitting the checkpoint ceiling so the app refuses first is #138. 6 GiB is an assumption, not a measurement; the worst-case formula lives in `docs/delta-client-v2-guide.md` ("Sizing note") — note the checkpoint term is `2 x` (the cron sweep and `deltaRebuildExecutor` are not mutually excluded), and orphans now outlive a container restart because an `emptyDir` is cleared only with the pod (#141). No API, DTO, migration, metric, S3-key or frontend change.
- wipe-prefix-sweep: The site-history wipe's post-commit prefix walk is bounded, resumable and honest (issue #122, consolidating #123 and #124). `S3PrefixLister` walks `ListObjectsV2` page by page and returns the pages already read plus `lastModified` and a truncation flag — `S3CheckpointStorage` and `S3FileStorageService` share it. The wipe skips objects whose S3 `LastModified` is in its own second or later on both `egress/{siteId}/` and `checkpoints/{siteId}/`. A prefix that could not be listed, or was listed only partially, is reported as `prefixesNotSwept` (distinct from `s3DeleteErrors`); the Danger zone tells the operator to repeat the wipe. `BatchDeletionService` and `BatchRetentionService` keep their complete-listing behaviour and fall back to recorded exact keys only on a truncated listing. No migration, configuration-key, gRPC, or S3-key change.
- checkpoint-rematerialize: A checkpoint table left without a snapshot is rematerialized from the existing frame, without waiting for new segments (issue #128). A scheduled build retries any row whose `s3_key_parquet` is null; a forced rebuild rematerializes every table from the frame (`rebuildFromFrame`). Neither path moves the pointer, re-uploads the frame, or publishes `CheckpointRecordedEvent`. A same-seq rematerialize that fails keeps a still-valid last-good key; after a full prune the frame is still enough. No API shape, DTO, migration, configuration, metric name or frontend change. See `docs/delta-client-v2-guide.md`.
- parquet-scratch-orphan-sweep: File-backed Parquet scratch left behind when a process dies between
  `createTempFile` and `finally` is swept by prefix and age (issue #127).
  `ParquetScratchOrphanSweeper` lists `delta.checkpoint.temp-dir` and
  `delta.batch-parquet.temp-dir` (deduplicated; they default to the same `java.io.tmpdir`),
  deletes regular files named `checkpoint-*` / `batch-parquet-*` whose last-modified time is
  strictly older than `delta.parquet.scratch-orphan-age-seconds`
  (`DELTA_PARQUET_SCRATCH_ORPHAN_AGE_SECONDS`, default **4 hours**), and runs at startup then
  every `delta.parquet.scratch-orphan-sweep-ms` (`DELTA_PARQUET_SCRATCH_ORPHAN_SWEEP_MS`, default
  1 hour). Frame scratch from #126 uses the same `checkpoint-` prefix, so it is swept too.
  Age is the only safe filter: a sibling replica may be writing into the same volume,
  and the batch-parquet lease is renewed for the life of a live build, so it is not a bound on
  file age. The writers still delete their own files on the happy path; this is the recovery
  for a persistent scratch volume. No REST, gRPC, DTO, metric, migration, or frontend change.
  See `docs/delta-client-v2-guide.md`, `docs/cr-unified-batch-parquet.md`.
- stream-checkpoint-frame: The checkpoint build streams the all-INSERT reload frame to a scratch file and uploads it with `RequestBody.fromFile` (issue #126). `CheckpointFrame.records` emits one `ChangeRecord` at a time, `ChangelogCodec.write` gzips to an `OutputStream`, `CappedOutputStream` applies `delta.checkpoint.max-temp-bytes` at the file, and `S3CheckpointStorage.uploadFrame` takes a `Path`. Crossing the ceiling aborts the build (the frame is the next seed); a single oversized table is still skipped. On-disk bytes are unchanged — `parse` still reads them. The site fold stays in heap. No API, DTO, proto, migration, configuration-key, meter, S3-key or frontend change. See `docs/delta-client-v2-guide.md`.
- order-dependent-test-flakes: Two `backend-test` flakes no longer depend on suite order or a one-second clock (issue #119). `BatchRetentionScheduleAdminControllerIntegrationTest` asserts the CONFIG fallback after `BaseIntegrationTest.clearAppSettings()` wipes the shared `app_settings` row (the table is not in `test-data.sql`). `SqlGenerationConcurrencyTest` holds the semaphore at the first statement after acquire and asserts `regenerateForBatch` via the queue gauge instead of `tryAcquire(1s)`. No API, DTO, migration, configuration or frontend change.
- checkpoint-parquet-on-disk: The V2 checkpoint build writes each table's snapshot to a scratch file and streams it to S3 (issue #112, absorbing #114), instead of encoding a whole table into a `byte[]`: `ParquetCheckpointWriter.writeParquet(Path, …)` takes an `Iterable` of rows, `S3CheckpointStorage.uploadParquet` takes a `Path`, and `CheckpointService` does write → upload → delete per table, so the peak of materialization is one row-group buffer plus one scratch file rather than one Parquet per table. An unusable scratch directory aborts the build rather than detaching every table's snapshot key (a write-time failure stays a per-table skip). The site fold stays in heap on purpose; the all-tables frame that used to sit beside it is file-backed as of #126. New config: `delta.parquet.row-group-bytes` (`DELTA_PARQUET_ROW_GROUP_BYTES`, default 16 MiB) for every V2 Parquet writer, and `delta.checkpoint.temp-dir` / `delta.checkpoint.max-temp-bytes` mirroring the batch-parquet keys; crossing the ceiling is counted as `delta.checkpoint.tables.unmaterialized{reason=parquet_failed}`. `FileOutputFile` and `ArtifactSizeLimitExceededException` are now package-level classes shared by both writers. No S3-key, meter-name, API, migration or frontend change.
- wipe-checkpoint-orphans: Site history wipe paginates `checkpoints/{siteId}/` after the database work (issue #118), because the `checkpoints` row is one per `(site, table)` and reused across builds — every superseded `seq=` snapshot was already unreferenced, and the `_frame/` reload frames were never referenced at all, so nothing else could remove them (dead bytes, not a stale read: a build overwrites the frame at the seq it ends on before advancing the pointer). Exact keys from the rows are kept as the fallback, each prefix is listed independently, and the key list is de-duplicated. The S3 delete phase is caught rather than thrown so a committed wipe never answers 500; every key handed to a failed phase is reported as `s3DeleteErrors` (a floor, not a census). Adds `S3CheckpointStorage.checkpointPrefix(siteId)`. No API shape, DTO, migration, configuration or frontend change. Follow-ups from review: #122 (no `lastModified` cut-off on the walk), #123 (under-reported sweep failures), #124 (a mid-pagination listing failure discards the pages already read).
- batch-parquet-idle-poll: An idle completed-batch Parquet poll no longer takes the cluster-wide `parquet-export-catalog-publish` advisory lock or moves `batch_parquet_catalog_watermark` (issue #115). `settleExpiredClaims()` reads `hasSpentExpiredClaims` (`SELECT EXISTS … LIMIT 1` over the existing partial claim index) first and opens the locked settle transaction only when there is something to abandon; when there is, `updated_at` is still stamped from the watermark under that lock, so `ABANDONED` ordering against `READY` siblings is unchanged. No API, migration, metric, or configuration change.
- checkpoint-csv-removal: The V2 checkpoint build no longer writes `snapshot.csv.gz` (issue #113) — typed Parquet is the only materialized format, and a table without a declared schema produces no artifact (counted as `delta.checkpoint.tables.unmaterialized`). Bit BI's `/api/v1/plugins/bit-bi/sites/{siteId}/files` serves `<table>.parquet` (breaking change for that client; the old `.csv.gz` name 404s), `CsvFileQueryService` → `CheckpointFileQueryService`, and owner/admin `checkpoints/{table}/download?format=csv` answers 410 Gone. `checkpoints.s3_key_csv` is kept — site wipe still deletes the objects earlier builds wrote (it is the only sweeper that reads them).
- 032-remove-client-api-v1: Retired `/api/dfc/**`, credential-based token issuance, V1-only branches, and HTTP multipart ingestion. V45 migrates stored sites to V2 and temporarily normalizes V1 writes from old pods during a rolling deployment. Historical uploaded CSV files remain readable through the Bit BI files API fallback.
- 029-batch-per-session: Batch = one Delta v2 ingestion session (see `docs/cr-batch-per-session.md`, `specs/029-batch-per-session/`). Continuous seals commit segments under the session's single batch (many segments : 1 batch; per-segment S3 keys `segments/{segmentId}.pb.gz`); no per-seal batch cycling, no empty tail batches; `BATCH_COMPLETED` once per session; Upload History list aggregates SUM(records)/DISTINCT tables SQL-side (`aggregateByBatchIds`); batch timeout for streaming batches counts from `batches.last_activity_at` (V41, touched at start/ack/seal) — the V2 sweeper exclusion is removed.
- 028-parquet-export-plugin: Parquet Export plugin (see `docs/parquet-export-plugin-guide.md`, `specs/028-parquet-export-plugin/`). Second Plugin SPI impl `parquet-export`: Basic Auth credentials minted at activation (login plaintext + BCrypt hash in plugin_data, shown once as `login:password`; rotation via `POST /api/v1/account/plugins/parquet-export/rotate-password`); `GET /api/v1/plugins/parquet-export/files` (Basic Auth, filters since/siteId/table/type=delta|checkpoint, per-account rate limit) registers one-time download links (`download_links`, V39; V40 unique login index); anonymous `GET /download/{token}` consumes atomically → 302 to ~60s presigned URL, then 410; purge scheduler; dedicated security filter chain (Order 4). Config `plugin.parquet-export.*`.
- 022-delta-client-v2: Delta Client v2 gRPC ingestion (see `docs/cr-delta-client-v2.md`, `docs/delta-client-v2-guide.md`, `specs/022-delta-client-v2/`). gRPC server on :9090 (`DeltaIngestionService`) — SessionStart/StreamChanges/SessionEnd/GetSyncState/SubmitSchema; the `delta/` aggregate (SiteSyncState, ChangelogSegment, Checkpoint), changelog fold + Parquet checkpoints (CSV removed by #113), event-driven per-segment delta Parquet egress. Migrations V29–V36. Sites default to `client_api_version = V2`.
- 025-delta-parquet-download: Per-batch delta Parquet download endpoints + UI pills (`BatchParquetDownloadService`, owner route `/api/v1/account/sites/{siteId}/delta/batches/{batchId}/tables/{table}/parquet`), documented in `docs/delta-client-v2-guide.md` ("Delta Parquet in the UI").
- 024-visual-language-migration: Entire frontend unified on the monitoring visual language (see `docs/cr-visual-language-migration.md`, `specs/024-visual-language-migration/`). Single token source `shared/ui/tokens.ts` (+ remapped shadcn CSS vars: `--primary` #3C82D8, `--radius` 10px; Tailwind semantic utilities `ink.*`/`brand.*`/`surface.*`/`hairline`/`separator`/`danger.*`/`warn.*`/`shadow-panel`). All `shared/ui/ui/*` primitives restyled (Badge = alpha pills `info|neutral|success|warning|critical|stalled` + `dot`; Button incl. `destructive-outline`/`compact`; hairline Table without uppercase headers; site-detail Tabs treatment as default; new `shared/ui/page-header.tsx`). Old language mechanically absent (grep audits in `specs/024-…/quickstart.md` = 0 hits). Visual-only: no API/behavior changes; P2 (owner lite segments) and `.dark` block untouched.
- 023-delta-sync-ui: UI layer over Delta v2 (see `docs/delta-client-v2-guide.md` "Delta Sync UI", `specs/022-delta-client-v2/ui-redesign-tasks.md`). Backend: REST `/api/v1/account/sites/{siteId}/delta/**` (owner) + `/api/v1/sites/{siteId}/delta/**` (admin) — sync-state, checkpoints + per-click presigned downloads, segments (admin), rebuild/rebaseline triggers, bulk site health; persistent rebaseline/rebuild flags (V35); full checkpoint Parquet reinstated (V36, reverts V34). Frontend: site-detail shell (`/account/sites/$siteId`, `/admin/sites/$siteId`) with Upload history + Delta Sync tabs, `widgets/delta-sync/DeltaSyncWidget` (lag track, activity sparkline/throughput, checkpoints Table|Cards, rebuild/re-baseline AlertDialogs), delta Batch Detail redesign, site-list sync-health pill, `features/delta-sync` (Zod DTOs, severity model, monitoring tokens). Pending product decisions: P1 Geist font (F13 skipped), P2 owner lite segments (segments/throughput admin-only).
- 021-unified-upload-api: Unified upload API consolidation across client API versions
- 020-sql-generation-optimization: Concurrency control (semaphore max 2), merge-join CSV diff algorithm (~6x→~1x memory), streaming S3 parsing, memory backpressure (heap threshold), thread pool reduction (10/20→4/8), eager GC. Config: `plugin.sql-generation.max-concurrent`, `heap-threshold-percent`, `semaphore-timeout-seconds`
- 019-site-types-postgres-cdc: SiteType (DBF/POSTGRES_CDC), site_schemas (JSONB), JSONL delta uploads, PK-aware SQL generation strategy. Auth V2: device flow + refresh tokens, site_name. See `docs/cr-site-types-postgres-cdc.md`, `docs/postgres-cdc-client-guide.md`
- 015-plugin-reinit: Plugin reinitialization (re-baseline). See `docs/reinit.md`
- 018-plugin-filtering: Added filtering (siteId, from, to) and siteDomain to plugin logs API, siteId filter to batches API, frontend PluginTabFilters component with site dropdown, date range, and page size (20, 30, 50, 100)
- 017-csv-file-initialization: Added baseline_batch_id to account_plugins, new /sites/{siteId}/files endpoints for CSV download, SQL generation skipped for baseline batch
- 016-global-error-handling: Added severity and isRead to ErrorLog, GlobalErrorUserController with user-facing endpoints, frontend GlobalErrorsWidget on Dashboard
- 014-plugin-history: Added Java 21 (LTS) + Spring Boot 3.5.6, Spring Security 6 (Auth0 OAuth2), Spring Data JPA, AWS SDK v2 (S3)
