# Plan — 046 Period folders (#407)

The CR and the server brief (see `spec.md`) are the design. This file records only the decisions
taken while implementing, package by package.

## П1 — `site_folders` and the migration to `default` (#410)

1. **Placement: the `site` aggregate.** The CR's hierarchy is Site → Folder → Table, and a folder
   outlives every sync-state reset (a wipe keeps folders, keys and generations). So
   `site/domain/SiteFolder` with `FolderRole`, `FolderStatus`, `FolderLoadState`,
   `SiteFolderRepository`; `site/infrastructure/JpaSiteFolderRepository`;
   `site/application/SiteFolderService`. `delta.application` already depends on `site.application`,
   so the ingestion path calls it without a new package cycle.
2. **Stored values are upper case** (`CURRENT`, `ACTIVE`, `PENDING`), the convention of every
   enum column here (`batches.status`, `batches.session_mode`), mapped with `@Enumerated(STRING)`.
   The wire spelling (`current`, `pending`) belongs to the contract packages, not to storage.
3. **`display_name` is nullable.** The CR requires 1–255 characters for a *declared* name, and a
   migrated `default`, or one created by an old Loader, was never declared. NULL means "the Loader
   has not named it"; П2 writes the declared name.
4. **`ordinal` is `BIGINT` checked to `0..4294967295`** — `uint32` on the wire, which an `INTEGER`
   cannot hold.
5. **Constraints in the database, not only in code:** key format `^[a-z][a-z0-9_]{0,15}$`; a
   `retired` folder is never `current`; `retired_at` is set exactly when the status is `retired`;
   one `current` per site among non-retired folders (partial unique index). A row is never
   deleted, which is what keeps a key from being reused.
6. **The migration rule for `loadState` is a pure function of `site_sync_state`:** `COMPLETE` when
   `last_applied_seq > 0` or `last_checkpoint_seq > 0`, and `rebaseline_requested = false`; else
   `PENDING`. "Historical state" is a sync-state row with `last_applied_seq > 0`, or any segment,
   batch, checkpoint or schema of the site.
7. **П1 creates rows and does not maintain transitions.** A commit's `complete` / `generation + 1`
   / `lastFullSessionSeq`, a wipe's `pending`, a schema's version are П6 and П3. Nothing reads these
   fields before those packages, and both re-derive them from their authoritative source in their
   own migration: `loadState` and `lastFullSessionSeq` by rule 6, the folder's schema version from
   `site_sync_state.schema_version`. `generation` starts counting at П6, from 0, as a migrated
   `default` does.
8. **The second path (an old Loader's first request) is one statement:** `INSERT … SELECT … WHERE
   NOT EXISTS (any folder of the site) ON CONFLICT DO NOTHING`. Two concurrent first requests both
   insert `default`; the second waits on the first's key and does nothing. It runs after a
   `SubmitSchema` with at least one table is stored, and on every `SessionStart` past the epoch
   guard. A site that already has folders is left alone — choosing among them is П4.
9. **`site_sync_state.legacy_folder_key` / `checkpoint_legacy_folder_key`** are added with the
   default `default` and not mapped yet: П11 maps and moves them. The second is nullable, since a
   wipe empties it (CR §5.1).
