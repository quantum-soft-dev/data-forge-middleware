# Tasks — 045 Checkpoint right after every full session (#408)

- [x] T01 V62 + `SiteSyncState` request fields and domain methods; both resets clear it — `SiteSyncStateCheckpointDueTest`
- [x] T02 Commit writes / clears the request; `CheckpointDueService`; `recordCheckpoint` clears a covered request — `DeltaSessionCommitServiceTest`, `DeltaSyncStateServiceTest`, `CheckpointDueServiceTest`
- [x] T03 `CheckpointDueDispatcher` (wake + sweep, claim, settle, durable backoff, cap) + metrics + guard inventories — `CheckpointDueDispatcherTest`, `ScheduledTaskInventoryTest`, `ScheduledTaskTestProfileCadenceTest`, `BackgroundConnectionDemandTest`
- [x] T04 Wired: request → published checkpoint at `forSeq`, #374 tail, rollback, DELTA, empty, nightly cover, busy claim, failure backoff; V62 backfill — `CheckpointAfterFullSessionIntegrationTest`, `CheckpointDueMigrationIntegrationTest`
- [x] T05 Bit BI `/state`: `checkpointPending`, `historyEmpty` — `BitBiV2QueryServiceTest`, `BitBiV2ApiContractTest`
- [x] T06 Sync-state DTO `checkpointDue` + Delta Sync UI "queued" — DTO test, frontend tests
- [x] T07 `PARQUET_1_0` explicit, encodings pinned — `ParquetCheckpointWriterTest`
- [ ] T08 Docs: `docs/cr-bitbi-parquet-plugin.md` decision 4 / protocol / `/state`, `docs/bitbi-integration.md`, `docs/delta-client-v2-guide.md`, `application.yml`, journals (CLAUDE.md, AGENTS.md), migration pointers
