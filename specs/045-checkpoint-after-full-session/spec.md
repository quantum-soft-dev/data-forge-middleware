# Spec — 045 Checkpoint right after every full session

Issue: #408. Source CR: `dbf-data-extractor/documents/cr-checkpoint-after-full-session-server.ru.md`
(the issue body is that CR). Client (`delta-ingestion.proto`) is unchanged.

## Problem

A checkpoint is built only by the nightly cron (`delta.checkpoint.cron`, `0 0 2 * * *`). A Bit BI v2
consumer starts from `/snapshot` and waits while `checkpointSeq = 0`, so every new site, every
re-baseline and every first load after a wipe waits up to a day before Bit BI can show anything.
Bit BI asked for a checkpoint right after **every full session**.

## What a full session is

Exactly a commit with `rebaseline = true` (every `FULL_SNAPSHOT` session, the first load of a site
included — `DeltaIngestionService`). Such a commit discards the old baseline in its transaction:
pointer 0, every `checkpoints` row gone, `baseline_epoch` bumped. The next build therefore takes the
cheap streamed path (#292), or #374's two-tick path when a DELTA tail is already behind the snapshot.

## Requirements

1. **R1 — the request is durable and committed with the session.** A full-session commit that
   recorded at least one segment writes a checkpoint request into `site_sync_state` in the same
   transaction: the session's last seq, the epoch it opened, when. A rolled-back commit leaves none.
2. **R2 — one request per site.** A new full session replaces the request; a wipe and an ordinary
   re-baseline clear it with the rest of the baseline.
3. **R3 — empty full session.** A full session that recorded no segment writes no request and clears
   any left from before.
4. **R4 — DELTA and CONTINUOUS** write no request and still wait for the night.
5. **R5 — served in the background.** A dispatcher woken after the commit, plus a periodic sweep,
   builds the site through the same claim (#345) and the same `buildCheckpoint` the nightly sweep
   uses. `SessionEnd` never waits for it.
6. **R6 — done means covered.** The request is cleared when the checkpoint pointer reaches
   `>= forSeq` in the same epoch — by the dispatcher's build or by any other build (nightly, forced).
   Cleared in the same write that moves the pointer.
7. **R7 — not lost.** A busy fold budget, a claim held by another replica, or a restart leaves the
   request in place; the next sweep takes it.
8. **R8 — failures back off durably.** A failed build spends an attempt and sets the next retry time
   in the database; a deferred build spends nothing. After the cap the dispatcher stops (ERROR +
   counter); the request stays visible and the nightly cron keeps trying.
9. **R9 — Bit BI `/state` shows it.** `checkpointPending {forSeq, since, state: queued|building}`
   while a request exists, absent otherwise; `historyEmpty` says a site has nothing to checkpoint.
10. **R10 — the sync-state surface says "queued"** (admin and owner projections, Delta Sync UI)
    instead of the next cron occurrence when a request exists.
11. **R11 — checkpoint Parquet stays readable by Bit BI's decoder**: writer version `PARQUET_1_0` set
    explicitly, no DELTA encodings, pinned by a test reading the encodings of a written file.
12. **R12 — metrics**: `delta.checkpoint.due` (gauge), `delta.checkpoint.due.wait` (timer),
    `delta.checkpoint.due.given-up` (counter); one INFO on request and one on publication.

## Out of scope

Period folders (`FOLDER_SNAPSHOT`), immediate checkpoints after DELTA/CONTINUOUS, the manual rebuild,
any client change.
