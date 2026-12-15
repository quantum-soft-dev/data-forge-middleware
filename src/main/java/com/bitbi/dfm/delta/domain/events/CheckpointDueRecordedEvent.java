package com.bitbi.dfm.delta.domain.events;

import java.util.UUID;

/**
 * A full session's commit wrote a checkpoint request for its site (issue #408). Published inside
 * the commit's transaction; the dispatcher wakes on it after the commit, so it never sees a request
 * that a rollback took back.
 *
 * @param siteId site the request is for
 * @param forSeq the seq the checkpoint must reach — the session's last seq
 * @param epoch  the baseline epoch the request was opened in
 */
public record CheckpointDueRecordedEvent(UUID siteId, long forSeq, long epoch) {
}
