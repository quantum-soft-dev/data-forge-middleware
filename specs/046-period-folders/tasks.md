# Tasks — 046 Period folders (#407)

## П1 — `site_folders` and the migration to `default` (#410)

- [x] T01 V63: `site_folders` + constraints + backfill `default`; `site_sync_state` legacy columns — `SiteFoldersMigrationIntegrationTest`
- [ ] T02 `SiteFolder` aggregate, repository, `SiteFolderService.ensureDefaultFolder` (once, concurrent) — `SiteFolderTest`, `SiteFolderServiceIntegrationTest`
- [ ] T03 Second path: `SubmitSchema` with tables and `SessionStart` create `default` — `DeltaIngestionService` tests
- [ ] T04 Docs: `docs/delta-client-v2-guide.md`, journals (CLAUDE.md, AGENTS.md), migration pointers
