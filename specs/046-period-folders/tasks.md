# Tasks — 046 Period folders (#407)

## П1 — `site_folders` and the migration to `default` (#410)

- [x] T01 V63: `site_folders` + constraints + backfill `default`; `site_sync_state` legacy columns — `SiteFoldersMigrationIntegrationTest`
- [x] T02 `SiteFolder` aggregate, repository, `SiteFolderService.ensureDefaultFolder` (once, concurrent) — `SiteFolderServiceIntegrationTest`
- [x] T03 Second path: `SubmitSchema` with tables and `SessionStart` create `default` — `DeltaIngestionDefaultFolderContractTest`, `DeltaIngestionSubmitSchemaContractTest`, `DeltaIngestionGetSyncStateContractTest`
- [x] T04 Docs: `docs/delta-client-v2-guide.md`, journals (CLAUDE.md, AGENTS.md), migration pointers

## П0 — the folder contract in the proto, no behaviour (#413)

- [x] T05 `delta-ingestion.proto` replaced with the client's text, blob `3bc1b75d…`
- [x] T06 `SessionStart` with `FOLDER_SNAPSHOT` or an unknown mode refused `INVALID_ARGUMENT`; folder RPCs `UNIMPLEMENTED`; no feature announced — `DeltaIngestionFolderContractOnlyTest`
- [x] T07 Docs: `docs/delta-client-v2-guide.md`, `docs/delta-v2-wire-contract-answers.md`, journals
