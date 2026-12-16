package com.bitbi.dfm.delta.application;

import com.bitbi.dfm.delta.domain.ChangelogSegmentRepository;
import com.bitbi.dfm.delta.domain.CheckpointDueSettlement;
import com.bitbi.dfm.delta.domain.CheckpointDueTicket;
import com.bitbi.dfm.delta.domain.SiteSyncState;
import com.bitbi.dfm.delta.domain.SiteSyncStateRepository;
import com.bitbi.dfm.delta.domain.events.CheckpointDueRecordedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A full session's checkpoint request (issue #408): written with the commit, served in the
 * background, cleared by the checkpoint that reaches it.
 *
 * <p>A checkpoint used to be built only by the nightly cron, so a Bit BI v2 consumer — which starts
 * from {@code /snapshot} and waits while the pointer is 0 — waited up to a day after every new site,
 * re-baseline and first load after a wipe. The request is the durable half of the fix: a row column
 * written in the commit's own transaction, so a rolled-back commit leaves none and a restart loses
 * none. The dispatcher only serves it.</p>
 *
 * @author Data Forge Team
 * @version 1.0.0
 */
@Service
public class CheckpointDueService {

    private static final Logger log = LoggerFactory.getLogger(CheckpointDueService.class);

    private final SiteSyncStateRepository repository;
    private final ChangelogSegmentRepository segmentRepository;
    private final DeltaMetrics metrics;
    private final ApplicationEventPublisher events;

    public CheckpointDueService(SiteSyncStateRepository repository, ChangelogSegmentRepository segmentRepository,
                                DeltaMetrics metrics, ApplicationEventPublisher events) {
        this.repository = repository;
        this.segmentRepository = segmentRepository;
        this.metrics = metrics;
        this.events = events;
    }

    /**
     * The site's standing request as a consumer should see it (issue #408): only a request of the
     * site's current baseline epoch — a stale one names a baseline that is gone and is dropped by
     * the next settle — and whether a build of the site is running right now.
     *
     * @param siteId the site
     * @return the request, or empty when none stands
     */
    @Transactional(readOnly = true)
    public Optional<PendingCheckpoint> pending(UUID siteId) {
        return repository.findBySiteId(siteId)
                .filter(SiteSyncState::hasCheckpointDue)
                .filter(state -> state.getCheckpointDueEpoch() != null
                        && state.getCheckpointDueEpoch() == state.getBaselineEpoch())
                .map(state -> new PendingCheckpoint(state.getCheckpointDueSeq(), state.getCheckpointDueAt(),
                        repository.isCheckpointClaimHeld(siteId)));
    }

    /**
     * Whether the site has any committed record a checkpoint could be built from (issue #408).
     *
     * @param siteId the site
     * @return {@code true} when at least one committed segment exists
     */
    @Transactional(readOnly = true)
    public boolean hasCommittedHistory(UUID siteId) {
        return segmentRepository.existsCommittedBySiteId(siteId);
    }

    /**
     * A standing checkpoint request, as {@link #pending} answers it.
     *
     * @param forSeq   the seq the checkpoint must reach
     * @param since    when the request was written (UTC)
     * @param building whether a build of the site holds its claim right now
     */
    public record PendingCheckpoint(long forSeq, LocalDateTime since, boolean building) {
    }

    /**
     * Write, or clear, the request a full session leaves behind. Runs inside the session's commit,
     * after the reset and the watermark move, so the row is already locked by the reset and the
     * request lands or rolls back with the commit.
     *
     * <p>A session that recorded nothing writes no request: there would be nothing to build, the
     * build would never move the pointer, and the request would never clear. The reset has already
     * cleared any earlier one; this clears it again rather than rely on that.</p>
     *
     * @param siteId           the site
     * @param lastSeq          the session's last seq — the seq the checkpoint must reach
     * @param recordedAnything whether the commit recorded at least one segment (tail or published)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void afterFullSession(UUID siteId, long lastSeq, boolean recordedAnything) {
        SiteSyncState state = repository.findBySiteId(siteId).orElseGet(() -> SiteSyncState.initial(siteId));
        if (!recordedAnything) {
            if (state.hasCheckpointDue()) {
                state.clearCheckpointDue();
                repository.save(state);
            }
            afterCommit(() -> log.info("Full session of site {} recorded nothing; no checkpoint requested",
                    siteId));
            return;
        }
        state.requestCheckpoint(lastSeq);
        repository.save(state);
        long epoch = state.getBaselineEpoch();
        events.publishEvent(new CheckpointDueRecordedEvent(siteId, lastSeq, epoch));
        afterCommit(() -> log.info("Checkpoint requested for site {} at seq {} (baseline epoch {}) "
                + "after a full session", siteId, lastSeq, epoch));
    }

    /**
     * A checkpoint served the request: report it once the pointer write commits. Called by the
     * pointer write itself ({@link DeltaSyncStateService#recordCheckpoint}), which cleared the
     * request in the same statement.
     *
     * @param siteId      the site
     * @param forSeq      the seq the request asked for
     * @param pointer     the checkpoint seq that served it
     * @param requestedAt when the request was written (UTC)
     */
    public void onCovered(UUID siteId, long forSeq, long pointer, LocalDateTime requestedAt) {
        afterCommit(() -> {
            Duration waited = requestedAt == null ? Duration.ZERO
                    : Duration.between(requestedAt, LocalDateTime.now(ZoneOffset.UTC));
            metrics.recordCheckpointDueWait(waited.toNanos());
            log.info("Checkpoint published for site {} at seq {}, serving the full session's request "
                    + "for seq {} after {} s", siteId, pointer, forSeq, waited.toSeconds());
        });
    }

    /**
     * The requests the dispatcher may serve now, oldest first (issue #408).
     *
     * @param maxAttempts the cap beyond which the dispatcher stops offering a request
     * @return servable requests
     */
    @Transactional(readOnly = true)
    public List<CheckpointDueTicket> findServable(int maxAttempts) {
        return repository.findServableCheckpointDue(maxAttempts, LocalDateTime.now(ZoneOffset.UTC));
    }

    /**
     * @return how many sites have a request standing
     */
    @Transactional(readOnly = true)
    public long countDue() {
        return repository.countCheckpointDue();
    }

    /**
     * After a dispatcher visit, clear the site's request if a checkpoint already serves it or it
     * names a discarded baseline. Under the row lock, in a short transaction of its own.
     *
     * @param siteId the site
     * @return what was found
     */
    @Transactional
    public CheckpointDueSettlement settle(UUID siteId) {
        return repository.findBySiteIdForUpdate(siteId).map(state -> {
            Long forSeq = state.getCheckpointDueSeq();
            Long epoch = state.getCheckpointDueEpoch();
            CheckpointDueSettlement settlement = state.settleCheckpointDueIfCovered();
            if (settlement == CheckpointDueSettlement.COVERED || settlement == CheckpointDueSettlement.STALE) {
                repository.save(state);
            }
            if (settlement == CheckpointDueSettlement.STALE) {
                log.info("Dropped the checkpoint request of site {} for seq {}: it named baseline epoch {}, "
                        + "the site is on {}", siteId, forSeq, epoch, state.getBaselineEpoch());
            }
            return settlement;
        }).orElse(CheckpointDueSettlement.NONE);
    }

    /**
     * Spend one attempt on the request the dispatcher read and hold it back until {@code retryAt}.
     * A request replaced or already charged in the meantime is left alone.
     *
     * @param ticket  the request as read
     * @param retryAt when it may be offered again (UTC)
     * @return whether the attempt was recorded
     */
    @Transactional
    public boolean recordFailure(CheckpointDueTicket ticket, LocalDateTime retryAt) {
        return repository.findBySiteIdForUpdate(ticket.siteId()).map(state -> {
            boolean recorded = state.recordCheckpointDueFailure(ticket.forSeq(), ticket.epoch(),
                    ticket.attempts(), retryAt);
            if (recorded) {
                repository.save(state);
            }
            return recorded;
        }).orElse(false);
    }

    /** Run {@code action} once the current transaction commits; at once outside a transaction. */
    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
