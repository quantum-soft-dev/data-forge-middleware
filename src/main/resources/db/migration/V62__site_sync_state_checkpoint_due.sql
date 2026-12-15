-- V62: a full session asks for a checkpoint right after it commits (issue #408)
--
-- A checkpoint used to be built only by the nightly cron, so a new site, a re-baseline or the first
-- load after a wipe waited up to a day before a Bit BI v2 consumer (which starts from /snapshot) could
-- show anything. Now a FULL_SNAPSHOT commit that recorded at least one segment writes a request into
-- its own site_sync_state row, in the commit's transaction, and a dispatcher builds the site in the
-- background. The request is cleared by the write that moves the checkpoint pointer to or past its
-- seq in its epoch, by a wipe and by a re-baseline (both discard the baseline it names).
--
-- The columns are mapped on SiteSyncState, unlike V59's claim: the entity is @DynamicUpdate, and only
-- the methods that own the request dirty these columns, each under the row lock.
--
-- checkpoint_due_attempts / _retry_at are the durable backoff of a failing build: a failed build
-- spends one and sets the next retry time, a deferred build spends nothing, so a build that keeps
-- failing is neither retried every minute nor after every restart.

ALTER TABLE site_sync_state
    ADD COLUMN checkpoint_due_seq      BIGINT,
    ADD COLUMN checkpoint_due_epoch    BIGINT,
    ADD COLUMN checkpoint_due_at       TIMESTAMP,
    ADD COLUMN checkpoint_due_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN checkpoint_due_retry_at TIMESTAMP;

-- A request is all three of its identity columns or none of them.
ALTER TABLE site_sync_state
    ADD CONSTRAINT chk_site_sync_state_checkpoint_due
        CHECK ((checkpoint_due_seq IS NULL AND checkpoint_due_epoch IS NULL AND checkpoint_due_at IS NULL)
            OR (checkpoint_due_seq IS NOT NULL AND checkpoint_due_epoch IS NOT NULL AND checkpoint_due_at IS NOT NULL));

COMMENT ON COLUMN site_sync_state.checkpoint_due_seq IS
    'The seq a checkpoint must reach to serve the full session that asked for it: that session''s '
    'last seq. NULL = no request (issue #408).';
COMMENT ON COLUMN site_sync_state.checkpoint_due_epoch IS
    'baseline_epoch the request was opened in. A request of another epoch names a discarded baseline '
    'and is dropped.';
COMMENT ON COLUMN site_sync_state.checkpoint_due_at IS
    'When the request was written, UTC. The dispatcher serves requests oldest first.';
COMMENT ON COLUMN site_sync_state.checkpoint_due_attempts IS
    'Failed builds spent on the request; a deferred build or a claim held elsewhere spends nothing.';
COMMENT ON COLUMN site_sync_state.checkpoint_due_retry_at IS
    'Not offered again before this instant, UTC; NULL = may be served now.';

-- The dispatcher's sweep reads the requested rows only, oldest first.
CREATE INDEX idx_site_sync_state_checkpoint_due
    ON site_sync_state (checkpoint_due_at)
    WHERE checkpoint_due_seq IS NOT NULL;

-- One-off: a site that is already waiting for its first checkpoint gets a request, so the release
-- serves it instead of leaving it to the night. Its seq is the last seq of the batch that holds the
-- site's first committed segment — what any successful build reaches: a snapshot with a tail behind
-- it is built in two ticks and the first ends there (#374), and a general fold goes further. A site
-- with no committed segment has nothing to checkpoint and gets none.
WITH first_segment AS (
    SELECT DISTINCT ON (site_id) site_id, batch_id
      FROM changelog_segments
     WHERE provisional = false
     ORDER BY site_id, first_seq, id
), due AS (
    SELECT f.site_id, MAX(c.last_seq) AS for_seq
      FROM first_segment f
      JOIN changelog_segments c
        ON c.site_id = f.site_id
       AND c.batch_id = f.batch_id
       AND c.provisional = false
     GROUP BY f.site_id
)
UPDATE site_sync_state s
   SET checkpoint_due_seq      = d.for_seq,
       checkpoint_due_epoch    = s.baseline_epoch,
       checkpoint_due_at       = CAST(current_timestamp AT TIME ZONE 'UTC' AS timestamp),
       checkpoint_due_attempts = 0,
       checkpoint_due_retry_at = NULL
  FROM due d
 WHERE d.site_id = s.site_id
   AND s.last_checkpoint_seq = 0;
