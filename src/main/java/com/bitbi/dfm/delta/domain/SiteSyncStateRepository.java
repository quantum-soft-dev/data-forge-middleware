package com.bitbi.dfm.delta.domain;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Repository interface for {@link SiteSyncState} persistence (Delta Client v2 — feature 022).
 *
 * @author Data Forge Team
 * @version 1.0.0
 */
public interface SiteSyncStateRepository {

    /**
     * Find the sync state for a site.
     *
     * @param siteId site identifier
     * @return optional sync state
     */
    Optional<SiteSyncState> findBySiteId(UUID siteId);

    /**
     * Load the sync state for a site under a pessimistic write lock — the per-site mutex a history
     * wipe holds for its whole transaction (issue #89), so concurrent wipes and session commits
     * serialize on the one row every ingestion path already touches.
     *
     * @param siteId site identifier
     * @return the locked sync state, or empty when the site has never synced
     */
    Optional<SiteSyncState> findBySiteIdForUpdate(UUID siteId);

    /**
     * Bulk-fetch sync states for a set of sites in one query (Delta Sync UI, B10 —
     * site-list health badge; avoids one query per site under 30 s polling).
     *
     * @param siteIds site identifiers
     * @return sync states of the sites that have one
     */
    List<SiteSyncState> findBySiteIdIn(Collection<UUID> siteIds);

    /**
     * Record that {@code GetSyncState} has answered NEED_REBASELINE for a site's pending request
     * (issue #84), as one conditional statement rather than a load-modify-save.
     * <p>
     * {@link SiteSyncState} is {@code @DynamicUpdate} with no {@code @Version}, so a read-then-write
     * stamp can land after a concurrent cancellation has cleared the request and leave the row
     * claiming the client was told about a request that no longer exists. The predicate makes the
     * write self-cancelling instead, and self-idempotent: 0 rows when already stamped.
     * </p>
     *
     * @param siteId site identifier
     * @param now    stamp to record
     * @return number of rows stamped (0 when no request is pending or it was already recorded)
     */
    int markRebaselineNotified(UUID siteId, java.time.LocalDateTime now);

    /**
     * Take a site's pending-wipe flag as one conditional statement (issue #89), so the Bit BI
     * baseline recapture runs exactly once per wipe however many checkpoint builds race for it.
     * <p>
     * The same reasoning as {@link #markRebaselineNotified}: {@link SiteSyncState} is
     * {@code @DynamicUpdate} with no {@code @Version}, so a read-then-write clear could be lost
     * against a concurrent write, and two builds could both believe they consumed the flag.
     * </p>
     * <p>
     * The epoch predicate scopes the take to the epoch the caller's checkpoint belongs to (issue
     * #142): a checkpoint event published just before a wipe committed refers to a history that no
     * longer exists, and letting it consume the new wipe's flag would recapture zero baselines and
     * lose the automatic re-initialization. Both counters are compared for the same reason
     * {@code CheckpointEpochGuard} compares both — an old pod mid-rollout moves {@code generation}
     * alone.
     * </p>
     *
     * @param siteId        site identifier
     * @param generation    the wire epoch the caller's checkpoint belongs to
     * @param baselineEpoch the baseline epoch the caller's checkpoint belongs to
     * @return 1 when this call consumed a pending wipe of that epoch, 0 otherwise
     */
    int clearWipePending(UUID siteId, long generation, long baselineEpoch);

    /**
     * Save (insert or update) the sync state.
     *
     * @param state sync state entity
     * @return saved entity
     */
    SiteSyncState save(SiteSyncState state);

    /**
     * Sites whose forced-rebuild flag is set (review r3): consumed by the startup recovery that
     * re-drives rebuilds orphaned by a restart between flag-commit and task execution.
     *
     * @return site identifiers with {@code rebuild_requested = true}
     */
    List<UUID> findSiteIdsWithRebuildRequested();

    /**
     * Checkpoint requests the dispatcher may serve now (issue #408): fewer than
     * {@code maxAttempts} failed builds and no retry time in the future, oldest request first.
     *
     * @param maxAttempts the dispatcher's cap ({@code delta.checkpoint.due.max-attempts})
     * @param now         the current instant (UTC)
     * @return the servable requests, oldest first
     */
    List<CheckpointDueTicket> findServableCheckpointDue(int maxAttempts, LocalDateTime now);

    /**
     * @return how many sites have a checkpoint request standing (issue #408)
     */
    long countCheckpointDue();

    /**
     * Whether a replica holds the site's checkpoint claim right now (issue #408): a live lease,
     * by the database's own UTC clock — the clock the claim was taken by (#345).
     *
     * @param siteId site identifier
     * @return {@code true} while a build, a prune or a forced rebuild of the site is running
     */
    boolean isCheckpointClaimHeld(UUID siteId);

    /**
     * Take the site's checkpoint claim for {@code token} if it is free or its lease has lapsed
     * (issue #345). One statement in its own short transaction, timed by the database's clock so
     * replicas whose clocks disagree still agree on who holds the site. A site with no sync-state
     * row yet gets one, so the claim covers every site a build can visit.
     *
     * @param siteId       site identifier
     * @param token        this visit's token; the only value that can later renew or release it
     * @param leaseSeconds how long the claim holds without a renewal
     * @return 1 when this token now holds the site, 0 when another live claim does
     */
    int claimCheckpointSite(UUID siteId, UUID token, long leaseSeconds);

    /**
     * Extend a claim this token still holds (issue #345). A token whose claim was taken over after
     * its lease lapsed changes nothing.
     *
     * @param siteId       site identifier
     * @param token        the holder's token
     * @param leaseSeconds the new lease, counted from now
     * @return 1 when renewed, 0 when this token no longer holds the site
     */
    int renewCheckpointSiteClaim(UUID siteId, UUID token, long leaseSeconds);

    /**
     * Free the site if this token still holds it (issue #345). A foreign or superseded token
     * changes nothing, so a late release cannot free a claim somebody else has since taken.
     *
     * @param siteId site identifier
     * @param token  the holder's token
     * @return 1 when released, 0 when this token no longer held the site
     */
    int releaseCheckpointSiteClaim(UUID siteId, UUID token);
}
