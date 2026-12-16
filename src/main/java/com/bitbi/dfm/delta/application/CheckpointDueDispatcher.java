package com.bitbi.dfm.delta.application;

import com.bitbi.dfm.delta.domain.CheckpointBuildAbort;
import com.bitbi.dfm.delta.domain.CheckpointDueSettlement;
import com.bitbi.dfm.delta.domain.CheckpointDueTicket;
import com.bitbi.dfm.delta.domain.events.CheckpointDueRecordedEvent;
import com.bitbi.dfm.shared.lifecycle.ApplicationShutdownSignal;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Serves full sessions' checkpoint requests in the background (issue #408).
 *
 * <p>The request is the source of truth (a column of {@code site_sync_state}, written with the
 * session's commit); this class only serves it — the {@link BatchParquetFinalizationWorker} shape.
 * One daemon thread and a queue of one, discarding on overflow: a wake that finds a drain already
 * queued is redundant, since that drain reads every servable request anyway. A commit wakes it
 * after the transaction; a periodic sweep picks up everything else — a restart, a deferral, a claim
 * that was held elsewhere, a retry whose pause has passed.</p>
 *
 * <p>One thread per replica, deliberately: one build at a time matches the fold budget (one per JVM,
 * #178) and keeps the snapshot writers and the scratch directory to one build's share. Replicas are
 * kept apart per site by the claim (#345), so N replicas serve at most N sites at once.</p>
 *
 * <p>A visit is the nightly sweep's, minus the wait and the prune: the same claim, the same
 * {@code buildCheckpoint}, with {@code mayWait = false} — a fold budget held by the 02:00 sweep is
 * not waited for; the next sweep tries again. Retention is left to the nightly visit.</p>
 *
 * <table>
 *   <caption>How a visit ends, and what it costs the request</caption>
 *   <tr><th>Ending</th><th>Request</th></tr>
 *   <tr><td>claim held elsewhere</td><td>stays; nothing spent</td></tr>
 *   <tr><td>build deferred behind the fold budget</td><td>stays; nothing spent</td></tr>
 *   <tr><td>build discarded under a new baseline</td><td>settled: a stale request is dropped</td></tr>
 *   <tr><td>the pod is shutting down</td><td>stays; nothing spent (#162)</td></tr>
 *   <tr><td>build returned, pointer reached forSeq</td><td>cleared</td></tr>
 *   <tr><td>build returned short of forSeq, or threw</td><td>one attempt spent, paused</td></tr>
 * </table>
 *
 * @author Data Forge Team
 * @version 1.0.0
 */
@Component
public class CheckpointDueDispatcher {

    private static final Logger log = LoggerFactory.getLogger(CheckpointDueDispatcher.class);

    static final String RETRY_DELAY_KEY = "delta.checkpoint.due.retry-delay-seconds";
    static final String MAX_ATTEMPTS_KEY = "delta.checkpoint.due.max-attempts";

    /** Doubling cap, in powers of two: from the 7th attempt the pause is 64 x the base delay. */
    private static final int MAX_DOUBLINGS = 6;

    private static final long SHUTDOWN_GRACE_SECONDS = 30L;

    private final CheckpointDueService dueService;
    private final CheckpointService checkpointService;
    private final CheckpointSiteClaim claim;
    private final DeltaSyncStateService syncStateService;
    private final DeltaMetrics metrics;
    private final ApplicationShutdownSignal shutdownSignal;
    private final int retryDelaySeconds;
    private final int maxAttempts;
    private final boolean enabled;
    private final ThreadPoolExecutor pool;

    public CheckpointDueDispatcher(CheckpointDueService dueService,
                                   CheckpointService checkpointService,
                                   CheckpointSiteClaim claim,
                                   DeltaSyncStateService syncStateService,
                                   DeltaMetrics metrics,
                                   ApplicationShutdownSignal shutdownSignal,
                                   @Value("${" + RETRY_DELAY_KEY + ":60}") int retryDelaySeconds,
                                   @Value("${" + MAX_ATTEMPTS_KEY + ":7}") int maxAttempts,
                                   @Value("${delta.checkpoint.due.enabled:true}") boolean enabled) {
        if (retryDelaySeconds < 1) {
            throw new IllegalArgumentException(RETRY_DELAY_KEY + " must be at least 1, but was " + retryDelaySeconds);
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException(MAX_ATTEMPTS_KEY + " must be at least 1, but was " + maxAttempts);
        }
        this.dueService = dueService;
        this.checkpointService = checkpointService;
        this.claim = claim;
        this.syncStateService = syncStateService;
        this.metrics = metrics;
        this.shutdownSignal = shutdownSignal;
        this.retryDelaySeconds = retryDelaySeconds;
        this.maxAttempts = maxAttempts;
        this.enabled = enabled;
        this.pool = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                runnable -> {
                    Thread thread = new Thread(runnable, "checkpoint-due-dispatcher");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.DiscardPolicy());
    }

    /**
     * Whether this replica serves requests at all ({@code delta.checkpoint.due.enabled}, default
     * true). Off, the requests are still written and cleared — by the commit and by any build that
     * reaches them, the nightly one included — and only the immediate build is lost. The test
     * profile turns it off so a full session committed by one test does not start a background
     * build in every cached context; the class that tests the dispatcher turns it back on.
     *
     * @return whether wakes and sweeps serve requests
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Wake after the commit that wrote a request, so the request is visible to the drain and a
     * rolled-back commit never wakes it.
     *
     * @param event the request a full session's commit wrote
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onCheckpointDueRecorded(CheckpointDueRecordedEvent event) {
        if (enabled) {
            pool.execute(this::drainOnce);
        }
    }

    /** The fallback that serves everything a wake did not: restarts, deferrals, paused retries. */
    @Scheduled(fixedDelayString = "${delta.checkpoint.due.sweep-ms:60000}",
            initialDelayString = "${delta.checkpoint.due.initial-delay-ms:0}")
    public void sweep() {
        if (enabled) {
            pool.execute(this::drainOnce);
        }
    }

    /**
     * Visit every request that may be served now, oldest first, once each, on the caller's thread.
     * What a wake and a sweep hand to the dispatcher thread; public so the integration suite can
     * drive one drain to completion. Safe beside a running drain: every build is under the site's
     * claim, and every write is conditional on the request it read.
     */
    public void drainNow() {
        drainOnce();
    }

    void drainOnce() {
        List<CheckpointDueTicket> tickets;
        try {
            tickets = dueService.findServable(maxAttempts);
        } catch (RuntimeException e) {
            log.warn("Could not list checkpoint requests; the next sweep retries: {}", e.getMessage());
            return;
        }
        for (CheckpointDueTicket ticket : tickets) {
            if (shutdownSignal.isShuttingDown()) {
                return;
            }
            serve(ticket);
        }
    }

    private void serve(CheckpointDueTicket ticket) {
        Optional<Visit> visit;
        try {
            visit = claim.runIfFree(ticket.siteId(), () -> build(ticket));
        } catch (RuntimeException e) {
            // Only the claim statement can land here: build() catches what the build throws. The
            // site was not visited, so nothing is spent — the next sweep asks again.
            log.warn("Could not claim site {} to serve its checkpoint request: {}",
                    ticket.siteId(), e.getMessage());
            return;
        }
        if (visit.isEmpty()) {
            log.debug("Site {} is held by another replica; its checkpoint request waits for the next sweep",
                    ticket.siteId());
            return;
        }
        Visit outcome = visit.get();
        if (outcome.failure() != null) {
            recordFailure(ticket, outcome.failure(), outcome.abort());
        }
    }

    /** One build under the claim. Never throws: every ending is a {@link Visit}. */
    private Visit build(CheckpointDueTicket ticket) {
        try {
            checkpointService.buildCheckpoint(ticket.siteId(), false);
        } catch (CheckpointFoldBudget.BuildDeferredException e) {
            log.debug("Checkpoint request of site {} deferred behind the fold budget: {}",
                    ticket.siteId(), e.getMessage());
            return Visit.NOTHING_SPENT;
        } catch (CheckpointService.BuildDiscardedException e) {
            // The baseline moved under the build. A new full session wrote its own request; an old
            // one named the discarded baseline and is dropped here.
            settleQuietly(ticket);
            return Visit.NOTHING_SPENT;
        } catch (CheckpointService.FramePresenceUnknownException e) {
            return failed(e.getMessage(), CheckpointBuildAbort.FRAME_UNAVAILABLE);
        } catch (RuntimeException e) {
            if (shutdownSignal.isShuttingDown()) {
                return Visit.NOTHING_SPENT;
            }
            return failed(e.getMessage(), CheckpointScheduler.classifyAbort(e));
        }
        CheckpointDueSettlement settlement = settleQuietly(ticket);
        if (settlement == CheckpointDueSettlement.PENDING && !shutdownSignal.isShuttingDown()) {
            return failed("the build published no checkpoint at seq " + ticket.forSeq(), null);
        }
        return Visit.NOTHING_SPENT;
    }

    private CheckpointDueSettlement settleQuietly(CheckpointDueTicket ticket) {
        try {
            return dueService.settle(ticket.siteId());
        } catch (RuntimeException e) {
            log.warn("Could not settle the checkpoint request of site {}: {}", ticket.siteId(), e.getMessage());
            return CheckpointDueSettlement.NONE;
        }
    }

    private Visit failed(String message, CheckpointBuildAbort abort) {
        return new Visit(message == null ? "no message" : message, abort);
    }

    private void recordFailure(CheckpointDueTicket ticket, String message, CheckpointBuildAbort abort) {
        if (abort != null) {
            try {
                // The same verdict the nightly visit leaves (#224); a no-op once the pointer moved.
                syncStateService.recordCheckpointBuildAbort(ticket.siteId(), abort, message);
            } catch (RuntimeException e) {
                log.warn("Could not persist the checkpoint-build abort for site {}: {}",
                        ticket.siteId(), e.getMessage());
            }
        }
        int spent = ticket.attempts() + 1;
        LocalDateTime retryAt = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(pauseSeconds(spent));
        boolean recorded;
        try {
            recorded = dueService.recordFailure(ticket, retryAt);
        } catch (RuntimeException e) {
            log.warn("Could not record the failed checkpoint build of site {}: {}", ticket.siteId(), e.getMessage());
            return;
        }
        if (!recorded) {
            log.info("Checkpoint request of site {} changed while its build failed; nothing spent", ticket.siteId());
            return;
        }
        if (spent >= maxAttempts) {
            metrics.checkpointDueGivenUp();
            log.error("Gave up serving the checkpoint request of site {} for seq {} after {} failed build(s) "
                    + "({}); the nightly build still serves it. Last failure: {}",
                    ticket.siteId(), ticket.forSeq(), spent, MAX_ATTEMPTS_KEY, message);
        } else {
            log.warn("Checkpoint build for the request of site {} at seq {} failed (attempt {} of {}), "
                    + "retrying after {}: {}", ticket.siteId(), ticket.forSeq(), spent, maxAttempts, retryAt, message);
        }
    }

    /** The pause after the {@code spent}-th failure: the base delay, doubled per attempt, up to 64 x. */
    private long pauseSeconds(int spent) {
        int doublings = Math.min(Math.max(spent - 1, 0), MAX_DOUBLINGS);
        return (long) retryDelaySeconds << doublings;
    }

    @PreDestroy
    void shutdown() {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Checkpoint request dispatcher did not finish within {}s; its request stays and the "
                        + "next process serves it", SHUTDOWN_GRACE_SECONDS);
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }

    /**
     * How one visit ended.
     *
     * @param failure the failure to charge the request with, or {@code null} when nothing is spent
     * @param abort   the abort to record beside it (#224), or {@code null}
     */
    private record Visit(String failure, CheckpointBuildAbort abort) {
        static final Visit NOTHING_SPENT = new Visit(null, null);
    }
}
