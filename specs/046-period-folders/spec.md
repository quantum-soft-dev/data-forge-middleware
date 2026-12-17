# 046 — Period folders: Site → Folder → Table (#407)

**Normative source:** the CR is owned by the client repository —
[`documents/cr-period-folders.ru.md`](https://github.com/quantum-soft-dev/dbf-data-extractor/blob/docs/176-period-folders-cr/documents/cr-period-folders.ru.md)
(rev. 5, 2026-12-17, quantum-soft-dev/dbf-data-extractor#176) — with DFM's work list in
[`documents/cr-period-folders-server.ru.md`](https://github.com/quantum-soft-dev/dbf-data-extractor/blob/docs/176-period-folders-cr/documents/cr-period-folders-server.ru.md).
This spec does not restate them. A design question settled there is changed there, not here.

## What the feature is

The accounting application opens a new folder per period; the previous one becomes an archive. The
Loader will read the current and the archive folders. DFM keeps them apart as
**Site → Folder → Table**, and serves Bit BI each folder as its own set of tables. Every site has
folders: a site that declared none is one folder with the reserved key `default`, and the data
already on DFM is that folder's data. Nothing is reloaded.

## How it is delivered

#407 is an epic. Each work package of the server brief (П1–П14) is a sub-ticket that lands in
`develop` with its own PR, under one rule: **for a site with the single folder `default`, nothing
observable changes** — not in gRPC, not in Bit BI v2, not in S3 keys. Packages that change
`delta-ingestion.proto` wait for the proto of quantum-soft-dev/dbf-data-extractor#176.

| Package | Ticket | Status |
|---|---|---|
| П0 the folder contract in `delta-ingestion.proto`, no behaviour | #413 | in progress |
| П1 `site_folders`, migration to `default` | #410 | in progress |
| П7 `folder_key` in DB keys, per-folder stats, full-session metadata | #411 | blocked by #410 |
| П2–П6, П8–П14 | filed as they become startable | — |

## П1 — acceptance (#410)

1. `site_folders` exists with the CR §7.1 columns, PK `(site_id, folder_key)`, one `current` among
   the non-retired folders of a site, rows never deleted, `ON DELETE CASCADE` from `sites`.
2. The migration gives every site with historical state a `default` folder with the CR §2.3
   initial values; `loadState` is derived from `site_sync_state`, never from a `FULL_SNAPSHOT`
   batch (retention removes those). A site with no history gets none.
3. The first request of an old Loader to a site with no folders — a `SubmitSchema` carrying tables,
   or a `SessionStart` — creates `default` (`current`, `active`, `pending`) exactly once, also
   under concurrency.
4. Nothing observable changes: gRPC, Bit BI v2, S3 keys and every existing test as before.
