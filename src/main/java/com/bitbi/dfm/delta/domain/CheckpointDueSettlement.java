package com.bitbi.dfm.delta.domain;

/**
 * What {@link SiteSyncState#settleCheckpointDueIfCovered()} found (issue #408).
 *
 * <p>{@link #COVERED} and {@link #STALE} both clear the request; they are told apart because they
 * mean different things to an operator — a checkpoint reached the requested seq, against a request
 * whose baseline is gone (a pod that predates #408 re-baselined or wiped the site without clearing
 * it).</p>
 */
public enum CheckpointDueSettlement {

    /** There was no request. */
    NONE,

    /** The request stands: the pointer has not reached its seq yet. */
    PENDING,

    /** The pointer reached the requested seq in the request's epoch; the request was cleared. */
    COVERED,

    /** The request named another baseline epoch and was dropped. */
    STALE
}
