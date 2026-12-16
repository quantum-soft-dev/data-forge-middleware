# Plan — 045 Checkpoint right after every full session (#408)

## Shape

| Layer | Change |
|---|---|
| database | **V62** — five `site_sync_state` columns (`checkpoint_due_seq`, `_epoch`, `_at`, `_attempts`, `_retry_at`), a partial index on the requested rows, and the one-off backfill (decision 1) |
| domain | `SiteSyncState`: the request as mapped fields; `requestCheckpoint`, `clearCheckpointDue`, `settleCheckpointDueIfCovered`, `recordCheckpointDueFailure`; both resets clear it. `CheckpointDueRecordedEvent` |
| application | `CheckpointDueService` (write at commit, settle, failure, listing, Bit BI view); `DeltaSyncStateService.recordCheckpoint` clears a covered request in the guarded pointer write; `CheckpointDueDispatcher` (wake after commit + sweep, one thread); `DeltaSessionCommitTransaction` writes the request; `CheckpointDueMetrics` (gauge) + `DeltaMetrics` (timer, counter) |
| plugin | `BitBiV2QueryService.state` → `checkpointPending`, `historyEmpty`; `BitBiV2SiteStateDto` |
| presentation | `DeltaSyncStateResponseDto.checkpointDue` on both projections |
| frontend | `features/delta-sync`: Zod field, the "queued" line in place of the next cron |
| Parquet | `ParquetCheckpointWriter`: `.withWriterVersion(PARQUET_1_0)` on both builders |

The build path is unchanged (#292/#374): nothing new in `CheckpointService`.

## Why the request is mapped on the entity

`SiteSyncState` is `@DynamicUpdate`, so a flush writes only dirty columns: a snapshot read before the
request was written cannot write it back unless it dirties those very columns, and only the methods
below do, each under the row lock (`findBySiteIdForUpdate` — the reset of a re-baseline, the guard of
a checkpoint write, the dispatcher's settle/failure). The claim columns of #345 stay unmapped; they
are written by statements that must not take the row lock.

## Writing, clearing

- Commit (`DeltaSessionCommitTransaction.commit`, `rebaseline = true`): after `advanceWatermark`,
  `requestCheckpoint(committedSeq, baselineEpoch)` when at least one segment was recorded (tail or
  published provisional), `clearCheckpointDue()` otherwise. The reset already cleared it, so an empty
  session leaves none. An event is published; the dispatcher wakes `AFTER_COMMIT`.
- Wipe and re-baseline resets clear it (the epoch moved; the request named a discarded baseline).
- `DeltaSyncStateService.recordCheckpoint` (always inside `CheckpointEpochGuard.inEpoch`, so under
  the row lock with the epoch verified): after the pointer move, a request of this epoch with
  `forSeq <= pointer` is cleared. The wait is timed and logged after commit.
- Dispatcher settle (after any build): a request of another epoch is dropped (a pod that predates
  this change can wipe without clearing it); a covered request is cleared (an idle build).

## Dispatcher

`CheckpointDueDispatcher`: one daemon thread, a queue of one, discard on overflow — the
`BatchParquetFinalizationWorker` shape: the row is the source of truth, the executor only serves it.
`wake()` from `@TransactionalEventListener(AFTER_COMMIT)`; `@Scheduled sweep()` every
`delta.checkpoint.due.sweep-ms` (60 000) hands the same drain to the pool. A drain lists the requests
that are retryable now (attempts below the cap, retry time passed or unset), oldest `checkpoint_due_at`
first, and visits each once:

`CheckpointSiteClaim.runIfFree(site, () -> buildCheckpoint(site, mayWait = false))`, then settle.

| Ending | Request |
|---|---|
| claim held elsewhere | stays; nothing spent |
| `BuildDeferredException` | stays; nothing spent |
| `BuildDiscardedException` | settle: a stale epoch is dropped, a new full session's request stays |
| shutdown (signal up) | stays; nothing spent (#162) |
| normal return, covered | cleared (by the pointer write or by settle) |
| normal return, not covered | a failure: the build produced no checkpoint at the requested seq |
| `FramePresenceUnknownException`, any other exception | a failure; `recordCheckpointBuildAbort` as the nightly visit does (#224) |

A failure is one conditional write under the row lock, scoped to the request it read (seq, epoch,
attempts), so a straggler cannot push a new full session's request into a cooldown.

## Decisions (CR §6)

1. **One-off request for sites already waiting: yes.** V62 gives every site with
   `last_checkpoint_seq = 0` and at least one committed segment a request. Its `forSeq` is the last
   seq of the batch that holds the site's first segment — what any successful build reaches: #374's
   prefix ends there, and a general fold goes further. The current epoch, `attempts = 0`, now (UTC).
2. **One dispatcher thread per replica.** One build at a time matches the fold budget (one per JVM,
   #178), keeps `delta.checkpoint.snapshot-writers` and the scratch directory to one build's share,
   and is far above the load (3–5 onboardings a month, ~5 full sessions on the worst day). Replicas
   are kept apart per site by the claim, so N replicas serve N sites at once at most.
3. **Retry law.** First pause `delta.checkpoint.due.retry-delay-seconds` (60), doubled per attempt,
   capped at 64x (~1 h) — the `QueueRetryBackoff` shape. Cap `delta.checkpoint.due.max-attempts` (7,
   about two hours of trying): then one ERROR, `delta.checkpoint.due.given-up`, and the dispatcher
   stops offering it; the nightly cron still builds the site and that build clears the request. Both
   keys refused below 1 by name (#185/#251).
4. **Row limit per checkpoint file: neither split nor refuse in this change.** A refusal would take
   the table's snapshot away from every consumer (Parquet Export, the UI, Bit BI v1) for a limit only
   one consumer has; the largest Bit BI client is ~4.4 M rows across four tables. Splitting a table
   into parts changes the `/snapshot` contract (one file per table) and is filed as its own theme
   ticket.
5. **Order and worst wait.** FIFO by `checkpoint_due_at`, one build at a time per replica, claims
   spread the rest across replicas. Worst wait = the builds queued before it plus, during the 02:00
   sweep, the sweep's hold of the fold budget (the dispatcher does not wait for the budget; it tries
   again on the next sweep, so a deferral costs at most a minute after the budget frees). Five full
   sessions on one day queue for minutes.
6. **An empty full session.** No request, no checkpoint, `checkpointSeq = 0`. `/state` answers
   `historyEmpty: true` while the site has no checkpoint, no request, no committed segment and no
   open session — a consumer stops waiting and shows an empty site. It flips to `false` with the
   first committed records, and stays `false` while a session is uploading (review round 1 of PR #409:
   a first load seals for hours into provisional segments and writes its request only at
   `SessionEnd`, so without the open session it read "empty" for the whole upload). Not a terminal state, and not an empty checkpoint (which would need a frame and a pointer
   for nothing).

## Rollout

One release. A pod predating V62's code writes no request (its full sessions wait for the night) and
does not clear one on a wipe — the dispatcher drops a request of another epoch. Rolling back is safe:
nothing but the dispatcher reads the columns.

## Tests

- Unit: `SiteSyncStateCheckpointDueTest`, `CheckpointDueServiceTest`, `CheckpointDueDispatcherTest`,
  `DeltaSessionCommitServiceTest` (request on a full session, none on DELTA, cleared on empty),
  `DeltaSyncStateServiceTest` (covered request cleared with the pointer), `BitBiV2QueryServiceTest`,
  `ParquetCheckpointWriterTest` (encodings), `DeltaSyncStateResponseDto` projections.
- Contract: `BitBiV2ApiContractTest` (`/state` with and without `checkpointPending`).
- Guards: `ScheduledTaskInventoryTest`, `ScheduledTaskTestProfileCadenceTest`,
  `BackgroundConnectionDemandTest` take the new tick and pool.
- Integration (Testcontainers + LocalStack): `CheckpointAfterFullSessionIntegrationTest` — a real
  full-session commit writes the request and the dispatcher publishes the checkpoint at its last seq;
  a snapshot with a DELTA tail lands at the snapshot's end (#374); a rolled-back commit leaves no
  request; DELTA writes none; an empty full session clears; a nightly build past `forSeq` clears; a
  busy claim leaves it; a failure backs off in the row. `CheckpointDueMigrationIntegrationTest` — the
  V62 backfill on a database of its own.

## Collisions

`CheckpointScheduler` (shared `classifyAbort` made package-private), `DeltaSyncStateService`,
`SiteSyncState`, `BitBiV2QueryService`, `docs/cr-bitbi-parquet-plugin.md`. Flyway **V62** (next
becomes V63).
